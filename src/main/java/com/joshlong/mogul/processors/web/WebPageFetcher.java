package com.joshlong.mogul.processors.web;

import com.joshlong.mogul.processors.web.WebPageRejectedException.Rejection;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpHeaders;
import org.springframework.boot.http.client.FilteredHostException;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.HttpComponentsHttpClientBuilder;
import org.springframework.boot.http.client.HttpCookieHandling;
import org.springframework.boot.http.client.HttpRedirects;

import java.io.ByteArrayOutputStream;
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

	/**
	 * @param url where the bytes came from, after any redirects
	 * @param truncated whether there was more than {@link #MAX_BYTES}
	 * @param charset what the server said the bytes are in, if it said anything we know
	 */
	record Fetched(URI url, byte[] body, boolean truncated, Charset charset) {
	}

	private final UrlPolicy policy;

	private final Duration deadline;

	private final CloseableHttpClient http;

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
		this.http = new HttpComponentsHttpClientBuilder() //
			.withCustomizer(builder -> builder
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
				.setUserAgent(USER_AGENT))
			.build(settings);
	}

	Fetched fetch(URI url) throws IOException, WebPageRejectedException {
		var deadline = System.nanoTime() + this.deadline.toNanos();
		var current = this.policy.check(url);
		for (var hop = 0; hop <= MAX_REDIRECTS; hop++) {
			var remaining = deadline - System.nanoTime();
			if (remaining <= 0)
				throw new SocketTimeoutException("no page within " + this.deadline);
			var request = new HttpGet(current);
			request.setHeader(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml;q=0.9");
			request.setHeader(HttpHeaders.ACCEPT_ENCODING, "identity");
			// the socket timeouts bound each read; this bounds the whole thing, so a
			// server that trickles out a byte at a time can't hold a worker forever
			var timer = CompletableFuture.runAsync(request::cancel,
					CompletableFuture.delayedExecutor(remaining, TimeUnit.NANOSECONDS));
			ClassicHttpResponse response = null;
			try {
				response = this.http.executeOpen(null, request, null);
				var status = response.getCode();
				if (REDIRECTS.contains(status)) {
					var location = response.getFirstHeader(HttpHeaders.LOCATION);
					if (location == null)
						throw new WebPageRejectedException(Rejection.REDIRECTS, "a " + status + " with no location");
					current = this.policy.check(this.redirect(current, location.getValue()));
					continue;
				}
				if (status / 100 != 2)
					throw new WebPageRejectedException(Rejection.forStatus(status), "the server answered " + status);
				var entity = response.getEntity();
				if (entity == null)
					throw new WebPageRejectedException(Rejection.EMPTY, "the server sent nothing");
				var contentType = ContentType.parse(entity.getContentType());
				if (contentType == null || !HTML.contains(contentType.mimeType()))
					throw new WebPageRejectedException(Rejection.CONTENT_TYPE,
							"the server says it sent [" + entity.getContentType() + "], not html");
				var encoding = entity.getContentEncoding();
				if (encoding != null && !encoding.isBlank() && !encoding.trim().equalsIgnoreCase("identity"))
					throw new WebPageRejectedException(Rejection.ENCODING,
							"the server sent [" + encoding + "] content, though we asked for none");
				var body = read(entity.getContent(), MAX_BYTES);
				return new Fetched(current, body.bytes(), body.truncated(), contentType.charset());
			} //
			catch (FilteredHostException e) {
				throw new WebPageRejectedException(Rejection.ADDRESS,
						"[" + e.getHost() + "] is not on the public internet");
			} //
			finally {
				timer.cancel(false);
				// closing a response reads the rest of its body, so that the connection
				// can
				// be used again. we never use one again, and whatever's left -- of a page
				// past MAX_BYTES, or of a pdf we refused -- could be gigabytes. so drop
				// the
				// connection first, and then there's nothing to read.
				request.cancel();
				closeQuietly(response);
			}
		}
		throw new WebPageRejectedException(Rejection.REDIRECTS, "more than " + MAX_REDIRECTS + " redirects");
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

	private static void closeQuietly(ClassicHttpResponse response) {
		if (response == null)
			return;
		try {
			response.close();
		} //
		catch (IOException e) {
			// the connection is already gone; there's nothing to tidy up
		}
	}

	@Override
	public void close() throws IOException {
		this.http.close();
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
