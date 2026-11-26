package com.joshlong.mogul.processors.web;

import com.joshlong.mogul.processors.web.WebPageRejectedException.Rejection;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.http.client.InetAddressFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * the fetcher against a real http server on this machine. the policy in most of these
 * lets this machine's loopback address through, and any port, since that's where the
 * server is; everything else about it is the production policy. the tests that matter
 * most are the ones where the server tries to send us somewhere we shouldn't go.
 */
class WebPageFetcherTest {

	private static final String PAGE = """
			<!doctype html>
			<html><head><title>A page</title></head><body><p>Hello, world.</p></body></html>
			""";

	private final AtomicInteger requests = new AtomicInteger();

	private HttpServer server;

	private WebPageFetcher fetcher;

	@BeforeEach
	void start() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		this.server.start();
		this.fetcher = new WebPageFetcher(loopbackToo(), Duration.ofSeconds(5));
	}

	@AfterEach
	void stop() throws IOException {
		this.fetcher.close();
		this.server.stop(0);
	}

	private static UrlPolicy loopbackToo() {
		return new UrlPolicy(InetAddressFilter.externalAddresses().or("127.0.0.0/8"), _ -> true);
	}

	private URI url(String path) {
		return URI.create("http://127.0.0.1:" + this.server.getAddress().getPort() + path);
	}

	private void serve(String path, HttpHandler handler) {
		this.server.createContext(path, exchange -> {
			this.requests.incrementAndGet();
			try (exchange) {
				handler.handle(exchange);
			}
		});
	}

	private static void respond(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
		if (contentType != null)
			exchange.getResponseHeaders().set("Content-Type", contentType);
		exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
		exchange.getResponseBody().write(body);
	}

	private static void redirect(HttpExchange exchange, String location) throws IOException {
		exchange.getResponseHeaders().set("Location", location);
		exchange.sendResponseHeaders(302, -1);
	}

	/** writes until the client hangs up (or a gigabyte, whichever is first) */
	private static void endless(HttpExchange exchange, String contentType) throws IOException {
		exchange.getResponseHeaders().set("Content-Type", contentType);
		exchange.sendResponseHeaders(200, 0);
		var chunk = new byte[64 * 1024];
		Arrays.fill(chunk, (byte) 'a');
		try {
			for (var i = 0; i < 16 * 1024; i++)
				exchange.getResponseBody().write(chunk);
		}
		catch (IOException e) {
			// the client went away, which is the point
		}
	}

	private Rejection rejectionFor(URI url) {
		try {
			this.fetcher.fetch(url);
		}
		catch (WebPageRejectedException e) {
			return e.rejection();
		}
		catch (IOException e) {
			throw new AssertionError("expected a rejection, got " + e, e);
		}
		throw new AssertionError("expected " + url + " to be refused");
	}

	@Test
	void fetchesAPage() throws Exception {
		this.serve("/page",
				exchange -> respond(exchange, 200, "text/html; charset=utf-8", PAGE.getBytes(StandardCharsets.UTF_8)));
		var fetched = this.fetcher.fetch(this.url("/page#a-fragment"));
		assertThat(new String(fetched.body(), StandardCharsets.UTF_8)).isEqualTo(PAGE);
		assertThat(fetched.truncated()).isFalse();
		assertThat(fetched.charset()).isEqualTo(StandardCharsets.UTF_8);
		assertThat(fetched.url().getFragment()).isNull();
	}

	@Test
	void followsRedirectsToThePage() throws Exception {
		this.serve("/old", exchange -> redirect(exchange, "/new"));
		this.serve("/new", exchange -> respond(exchange, 200, "text/html", PAGE.getBytes(StandardCharsets.UTF_8)));
		var fetched = this.fetcher.fetch(this.url("/old"));
		assertThat(fetched.url().getPath()).isEqualTo("/new");
		assertThat(fetched.body()).isNotEmpty();
	}

	@Test
	void refusesARedirectToTheMetadataServer() {
		this.serve("/sneaky",
				exchange -> redirect(exchange, "http://169.254.169.254/computeMetadata/v1/instance/token"));
		assertThat(this.rejectionFor(this.url("/sneaky"))).isEqualTo(Rejection.ADDRESS);
	}

	@Test
	void refusesARedirectIntoThePrivateNetwork() {
		this.serve("/sneaky", exchange -> redirect(exchange, "http://10.0.0.1/"));
		assertThat(this.rejectionFor(this.url("/sneaky"))).isEqualTo(Rejection.ADDRESS);
	}

	@Test
	void refusesARedirectToSomethingOtherThanTheWeb() {
		this.serve("/sneaky", exchange -> redirect(exchange, "file:///etc/passwd"));
		assertThat(this.rejectionFor(this.url("/sneaky"))).isEqualTo(Rejection.ADDRESS);
	}

	@Test
	void refusesThisMachineWithTheProductionAddressFilter() throws IOException {
		// any port, but only the public internet: the address filter alone has to stop
		// it,
		// inside the client's own dns lookup, before any request is made
		this.serve("/page", exchange -> respond(exchange, 200, "text/html", PAGE.getBytes(StandardCharsets.UTF_8)));
		try (var production = new WebPageFetcher(new UrlPolicy(InetAddressFilter.externalAddresses(), _ -> true))) {
			assertThatThrownBy(() -> production.fetch(this.url("/page"))).isInstanceOf(WebPageRejectedException.class)
				.extracting(e -> ((WebPageRejectedException) e).rejection())
				.isEqualTo(Rejection.ADDRESS);
		}
		assertThat(this.requests).hasValue(0);
	}

	@Test
	void givesUpOnRedirectLoops() {
		this.serve("/loop", exchange -> redirect(exchange, "/loop"));
		assertThat(this.rejectionFor(this.url("/loop"))).isEqualTo(Rejection.REDIRECTS);
		assertThat(this.requests).hasValue(WebPageFetcher.MAX_REDIRECTS + 1);
	}

	@Test
	void refusesErrors() {
		this.serve("/missing", exchange -> respond(exchange, 404, "text/html", "<p>no</p>".getBytes()));
		this.serve("/gone", exchange -> respond(exchange, 410, "text/html", "<p>no</p>".getBytes()));
		this.serve("/forbidden", exchange -> respond(exchange, 403, "text/html", "<p>no bots</p>".getBytes()));
		this.serve("/slow-down", exchange -> respond(exchange, 429, "text/html", "<p>later</p>".getBytes()));
		this.serve("/broken", exchange -> respond(exchange, 503, "text/html", "<p>oops</p>".getBytes()));
		this.serve("/teapot", exchange -> respond(exchange, 418, "text/html", "<p>tea</p>".getBytes()));
		assertThat(this.rejectionFor(this.url("/missing"))).isEqualTo(Rejection.NOT_FOUND);
		assertThat(this.rejectionFor(this.url("/gone"))).isEqualTo(Rejection.NOT_FOUND);
		assertThat(this.rejectionFor(this.url("/forbidden"))).isEqualTo(Rejection.BLOCKED);
		assertThat(this.rejectionFor(this.url("/slow-down"))).isEqualTo(Rejection.BLOCKED);
		assertThat(this.rejectionFor(this.url("/broken"))).isEqualTo(Rejection.SERVER_ERROR);
		assertThat(this.rejectionFor(this.url("/teapot"))).isEqualTo(Rejection.STATUS);
	}

	@Test
	void refusesWhatIsNotHtmlWithoutReadingIt() {
		this.serve("/big.pdf", exchange -> endless(exchange, "application/pdf"));
		var started = System.nanoTime();
		assertThat(this.rejectionFor(this.url("/big.pdf"))).isEqualTo(Rejection.CONTENT_TYPE);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
	}

	@Test
	void refusesAMissingContentType() {
		this.serve("/untyped", exchange -> respond(exchange, 200, null, PAGE.getBytes(StandardCharsets.UTF_8)));
		assertThat(this.rejectionFor(this.url("/untyped"))).isEqualTo(Rejection.CONTENT_TYPE);
	}

	@Test
	void refusesCompressedContent() {
		this.serve("/gzipped", exchange -> {
			exchange.getResponseHeaders().set("Content-Encoding", "gzip");
			respond(exchange, 200, "text/html", new byte[] { 0x1f, (byte) 0x8b, 8, 0 });
		});
		assertThat(this.rejectionFor(this.url("/gzipped"))).isEqualTo(Rejection.ENCODING);
	}

	@Test
	void stopsReadingAtTheLimit() throws Exception {
		this.serve("/huge", exchange -> endless(exchange, "text/html"));
		var started = System.nanoTime();
		var fetched = this.fetcher.fetch(this.url("/huge"));
		assertThat(fetched.body()).hasSize(WebPageFetcher.MAX_BYTES);
		assertThat(fetched.truncated()).isTrue();
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
	}

	@Test
	void givesUpOnAServerThatTrickles() {
		this.serve("/slow", exchange -> {
			exchange.getResponseHeaders().set("Content-Type", "text/html");
			exchange.sendResponseHeaders(200, 0);
			try {
				for (var i = 0; i < 120; i++) {
					exchange.getResponseBody().write('<');
					exchange.getResponseBody().flush();
					Thread.sleep(500);
				}
			}
			catch (IOException | InterruptedException e) {
				// the client went away, which is the point
			}
		});
		var started = System.nanoTime();
		assertThatThrownBy(() -> this.fetcher.fetch(this.url("/slow"))).isInstanceOf(IOException.class);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(8));
	}

}
