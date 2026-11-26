package com.joshlong.mogul.processors.web;

import com.joshlong.mogul.processors.ProcessorRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.http.client.InetAddressFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * what goes back to the api: a page's title and text, or why it wasn't read. never the
 * page itself.
 */
class WebPageProcessorTest {

	private HttpServer server;

	private WebPageProcessor processor;

	@BeforeEach
	void start() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		this.server.createContext("/post", exchange -> {
			try (exchange) {
				var body = """
						<html><head><title>A post</title></head>
						<body><article><p>What the post says.</p></article><script>evil()</script></body></html>
						""".getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
			}
		});
		this.server.start();
		this.processor = new WebPageProcessor(
				new UrlPolicy(InetAddressFilter.externalAddresses().or("127.0.0.0/8"), _ -> true));
	}

	@AfterEach
	void stop() throws Exception {
		this.processor.destroy();
		this.server.stop(0);
	}

	private Map<String, Object> process(String url) throws Exception {
		return this.processor.process(new ProcessorRequest(WebPageProcessor.PROCESSOR_ID, "a-correlation-id",
				Map.of(WebPage.URL, url, "noteId", 42L)));
	}

	@Test
	void repliesWithTheTitleAndText() throws Exception {
		var reply = this.process("http://127.0.0.1:" + this.server.getAddress().getPort() + "/post");
		assertThat(reply).containsEntry(WebPage.TITLE, "A post")
			.containsEntry(WebPage.TEXT, "What the post says.")
			.containsEntry(WebPage.TRUNCATED, false)
			.doesNotContainKey(WebPage.REJECTION);
	}

	@Test
	void repliesWithWhyAPageWasRefused() throws Exception {
		assertThat(this.process("http://169.254.169.254/computeMetadata/v1/"))
			.isEqualTo(Map.of(WebPage.REJECTION, "address"));
		assertThat(this.process("not a url")).isEqualTo(Map.of(WebPage.REJECTION, "address"));
		assertThat(this.process("http://127.0.0.1:" + this.server.getAddress().getPort() + "/missing"))
			.isEqualTo(Map.of(WebPage.REJECTION, "not-found"));
	}

	@Test
	void theProductionPolicyRefusesThisMachine() throws Exception {
		var production = new WebPageProcessor();
		try {
			var reply = production.process(new ProcessorRequest(WebPageProcessor.PROCESSOR_ID, "a-correlation-id",
					Map.of(WebPage.URL, "http://127.0.0.1:" + this.server.getAddress().getPort() + "/post")));
			assertThat(reply).isEqualTo(Map.of(WebPage.REJECTION, "address"));
		}
		finally {
			production.destroy();
		}
	}

}
