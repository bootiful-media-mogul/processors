package com.joshlong.mogul.processors.web;

import com.joshlong.mogul.processors.web.WebPageRejectedException.Rejection;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner;
import org.apache.hc.core5.concurrent.Cancellable;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.FilteredHostException;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.HttpCookieHandling;
import org.springframework.boot.http.client.HttpRedirects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * gets a page's bytes, and only a page's: one {@code GET}, to an address the
 * {@link UrlPolicy} allows, for something that says it's html, and no more than
 * {@link #MAX_BYTES} of it, within a deadline ({@link #DEADLINE}, unless a test says
 * otherwise).
 * <p>
 * the client sends nothing of ours: no cookies, no credentials, no proxy. it doesn't ask
 * for compression (so there's nothing to decompress, and no way to make a small response
 * into a huge one), and it follows redirects itself, so every hop goes back through the
 * policy.
 * <p>
 * it's a {@link RestClient} over Apache's HttpClient. spring's response, when closed,
 * reads whatever's left of the body so the connection can be reused; we never reuse one,
 * and what's left could be gigabytes. so every request is registered, from inside
 * HttpClient's own exec chain, with a {@link Cancellation}, and cancelled -- which drops
 * the connection -- before its response is closed, and when the deadline passes.
 */
class WebPageFetcher implements AutoCloseable {

	static final int MAX_BYTES = 2 * 1024 * 1024;

	static final int MAX_REDIRECTS = 5;

	static final Duration DEADLINE = Duration.ofSeconds(30);

	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

	private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);

	private static final String USER_AGENT = "Mozilla/5.0 (compatible; Mogul/1.0; reads a page to summarize it)";

	private static final Set<String> HTML = Set.of("text/html", "application/xhtml+xml");

	private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

	/** the {@link Cancellation} for the request this thread is making, if any */
	private static final ScopedValue<Cancellation> CANCELLATION = ScopedValue.newInstance();

	/**
	 * @param url where the bytes came from, after any redirects
	 * @param truncated whether there was more than {@link #MAX_BYTES}
	 * @param charset what the server said the bytes are in, if it said anything we know
	 */
	record Fetched(URI url, byte[] body, boolean truncated, Charset charset) {
	}

	private final UrlPolicy policy;

	private final Duration deadline;

	private final HttpComponentsClientHttpRequestFactory requestFactory;

	private final RestClient http;

	WebPageFetcher(UrlPolicy policy) {
		this(policy, DEADLINE);
	}

	WebPageFetcher(UrlPolicy policy, Duration deadline) {
		this.policy = policy;
		this.deadline = deadline;
		var settings = HttpClientSettings.defaults()
			.withRedirects(HttpRedirects.DONT_FOLLOW)
			.withCookieHandling(HttpCookieHandling.DISABLE)
			.withTimeouts(CONNECT_TIMEOUT, READ_TIMEOUT)
			.withInetAddressFilter(policy.addresses());
		this.requestFactory = ClientHttpRequestFactoryBuilder.httpComponents()
			.withHttpClientCustomizer(builder -> builder
				// boot's builder honours the system's proxy settings. a proxy would look
				// the host up itself, on the far side of the address filter.
				.setRoutePlanner(new DefaultRoutePlanner(DefaultSchemePortResolver.INSTANCE))
				// one request per connection: a cancelled read closes the socket instead
				// of draining whatever's left of a body we've stopped reading
				.setConnectionReuseStrategy((_, _, _) -> false)
				.disableCookieManagement()
				.disableAuthCaching()
				.disableContentCompression()
				.disableAutomaticRetries()
				// spring doesn't hand us the request it gives HttpClient, so HttpClient
				// hands it over here, before it connects, to whoever's waiting to
				// cancel it
				.addExecInterceptorFirst("cancellation", (request, scope, chain) -> {
					if (CANCELLATION.isBound() && scope.originalRequest instanceof Cancellable cancellable)
						CANCELLATION.get().watch(cancellable);
					return chain.proceed(request, scope);
				}))
			.build(settings);
		this.http = RestClient.builder()
			.requestFactory(this.requestFactory)
			.defaultHeader(HttpHeaders.USER_AGENT, USER_AGENT)
			.defaultHeader(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml;q=0.9")
			.defaultHeader(HttpHeaders.ACCEPT_ENCODING, "identity")
			.build();
	}

	Fetched fetch(URI url) throws IOException, WebPageRejectedException {
		var deadline = System.nanoTime() + this.deadline.toNanos();
		var current = this.policy.check(url);
		for (var hop = 0; hop <= MAX_REDIRECTS; hop++) {
			var remaining = deadline - System.nanoTime();
			if (remaining <= 0)
				throw new SocketTimeoutException("no page within " + this.deadline);
			var cancellation = new Cancellation();
			// the socket timeouts bound each read; this bounds the whole thing, so a
			// server that trickles out a byte at a time can't hold a worker forever
			var timer = CompletableFuture.runAsync(cancellation::cancel,
					CompletableFuture.delayedExecutor(remaining, TimeUnit.NANOSECONDS));
			ClientHttpResponse response = null;
			try {
				response = this.open(current, cancellation);
				var status = response.getStatusCode().value();
				if (REDIRECTS.contains(status)) {
					var location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
					if (location == null)
						throw new WebPageRejectedException(Rejection.REDIRECTS, "a " + status + " with no location");
					current = this.policy.check(this.redirect(current, location));
					continue;
				}
				if (status / 100 != 2)
					throw new WebPageRejectedException(Rejection.forStatus(status), "the server answered " + status);
				if (status == 204 || status == 205)
					throw new WebPageRejectedException(Rejection.EMPTY, "the server sent nothing");
				var header = response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE);
				var contentType = ContentType.parse(header);
				if (contentType == null || !HTML.contains(contentType.mimeType()))
					throw new WebPageRejectedException(Rejection.CONTENT_TYPE,
							"the server says it sent [" + header + "], not html");
				var encoding = response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING);
				if (encoding != null && !encoding.isBlank() && !encoding.trim().equalsIgnoreCase("identity"))
					throw new WebPageRejectedException(Rejection.ENCODING,
							"the server sent [" + encoding + "] content, though we asked for none");
				var body = read(response.getBody(), MAX_BYTES);
				return new Fetched(current, body.bytes(), body.truncated(), contentType.charset());
			} //
			finally {
				timer.cancel(false);
				// drop the connection first, so that closing the response -- which reads
				// the rest of the body -- finds nothing left to read
				cancellation.cancel();
				if (response != null)
					response.close();
			}
		}
		throw new WebPageRejectedException(Rejection.REDIRECTS, "more than " + MAX_REDIRECTS + " redirects");
	}

	/** sends the request and returns the response, open, whatever its status */
	private ClientHttpResponse open(URI url, Cancellation cancellation) throws IOException, WebPageRejectedException {
		try {
			return ScopedValue.where(CANCELLATION, cancellation)
				.call(() -> this.http.get().uri(url).exchange((_, response) -> response, false));
		} //
		catch (FilteredHostException e) {
			throw new WebPageRejectedException(Rejection.ADDRESS,
					"[" + e.getHost() + "] is not on the public internet");
		} //
		catch (ResourceAccessException e) {
			if (e.getCause() instanceof IOException io)
				throw io;
			throw e;
		}
	}

	/**
	 * cancels a request, whether it's been sent yet or not: one registered after the
	 * cancellation is cancelled as soon as it's registered
	 */
	private static final class Cancellation {

		private Cancellable request;

		private boolean cancelled;

		synchronized void watch(Cancellable request) {
			if (this.cancelled)
				request.cancel();
			else
				this.request = request;
		}

		synchronized void cancel() {
			this.cancelled = true;
			if (this.request != null)
				this.request.cancel();
		}

	}

	private URI redirect(URI from, String location) throws WebPageRejectedException {
		try {
			return from.resolve(location.trim());
		} //
		catch (IllegalArgumentException e) {
			throw new WebPageRejectedException(Rejection.REDIRECTS, "a redirect we can't follow: " + e.getMessage());
		}
	}

	private record Body(byte[] bytes, boolean truncated) {
	}

	private static Body read(InputStream in, int max) throws IOException {
		var out = new ByteArrayOutputStream();
		var buffer = new byte[16 * 1024];
		var total = 0;
		while (total < max) {
			var read = in.read(buffer, 0, Math.min(buffer.length, max - total));
			if (read < 0)
				return new Body(out.toByteArray(), false);
			out.write(buffer, 0, read);
			total += read;
		}
		return new Body(out.toByteArray(), in.read() >= 0);
	}

	@Override
	public void close() throws IOException {
		if (this.requestFactory.getHttpClient() instanceof Closeable client)
			client.close();
	}

	/** just enough of a {@code Content-Type} header to know what it says */
	record ContentType(String mimeType, Charset charset) {

		static ContentType parse(String header) {
			if (header == null || header.isBlank())
				return null;
			var parts = header.split(";");
			var mimeType = parts[0].trim().toLowerCase(Locale.ROOT);
			Charset charset = null;
			for (var i = 1; i < parts.length; i++) {
				var parameter = parts[i].trim();
				var equals = parameter.indexOf('=');
				if (equals > 0 && parameter.substring(0, equals).trim().equalsIgnoreCase("charset"))
					charset = charset(parameter.substring(equals + 1).trim().replace("\"", "").replace("'", ""));
			}
			return new ContentType(mimeType, charset);
		}

		private static Charset charset(String name) {
			try {
				return Charset.forName(name);
			} //
			catch (IllegalArgumentException e) {
				// a charset we don't know: leave it to the parser to work out
				return null;
			}
		}

	}

}
