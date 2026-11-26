package com.joshlong.mogul.processors.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlPolicyTest {

	private final UrlPolicy policy = UrlPolicy.publicWeb();

	@ParameterizedTest
	@ValueSource(strings = { "https://spring.io/blog", "http://example.com/a?b=c", "https://example.com:443/",
			"http://example.com:80/", "https://example.com./trailing-dot", "http://8.8.8.8/" })
	void allowsTheWeb(String url) throws Exception {
		assertThat(this.policy.check(URI.create(url))).isNotNull();
	}

	@ParameterizedTest
	@ValueSource(strings = { "file:///etc/passwd", "ftp://example.com/", "javascript:alert(1)", "/relative",
			"https://user:secret@example.com/", "https://example.com:8080/", "http://example.com:15672/",
			"http://localhost/", "http://rabbitmq/", "http://api:8080/", "http://metadata.google.internal/",
			"http://printer.local/", "http://anything.localhost/", "http://router.home.arpa/" })
	void refusesWhatIsNotThePublicWeb(String url) {
		assertThatThrownBy(() -> this.policy.check(URI.create(url))).isInstanceOf(WebPageRejectedException.class)
			.extracting(e -> ((WebPageRejectedException) e).rejection())
			.isEqualTo(WebPageRejectedException.Rejection.ADDRESS);
	}

	@Test
	void dropsTheFragment() throws Exception {
		assertThat(this.policy.check(URI.create("https://example.com/a?b=c#d")))
			.isEqualTo(URI.create("https://example.com/a?b=c"));
	}

	@ParameterizedTest
	@ValueSource(strings = { "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1",
			"0.0.0.0", "224.0.0.1", "255.255.255.255", "::1", "fd00::1", "fe80::1", "64:ff9b::a00:1",
			"::ffff:127.0.0.1", "2002:a00:1::1" })
	void theAddressFilterRefusesWhatIsNotOnThePublicInternet(String address) throws Exception {
		assertThat(this.policy.addresses().matches(InetAddress.getByName(address))).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "8.8.8.8", "1.1.1.1", "151.101.1.69", "2001:4860:4860::8888" })
	void theAddressFilterAllowsThePublicInternet(String address) throws Exception {
		assertThat(this.policy.addresses().matches(InetAddress.getByName(address))).isTrue();
	}

}
