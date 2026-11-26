package com.joshlong.mogul.processors.web;

import com.joshlong.mogul.processors.web.WebPageRejectedException.Rejection;
import org.springframework.boot.http.client.InetAddressFilter;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * where a fetch may go. a note's url is whatever somebody typed or clipped, so it's
 * treated as hostile: http or https only, on their usual ports, with no credentials in
 * it, to a host on the public internet. never this machine, the cluster's network, or the
 * cloud's metadata server.
 * <p>
 * {@link #check(URI)} looks at the url itself, and runs again on every redirect. the
 * {@link #addresses() addresses} are checked by the http client's own dns resolver (see
 * {@link WebPageFetcher}), so the addresses checked are the addresses connected to: a dns
 * answer that changes between a check and the connect can't get around it.
 *
 * @param addresses which resolved addresses may be connected to
 * @param ports which explicit ports a url may name
 */
record UrlPolicy(InetAddressFilter addresses, IntPredicate ports) {

	private static final Set<String> SCHEMES = Set.of("http", "https");

	// these never name anything on the public internet, whatever they resolve to
	private static final List<String> PRIVATE_SUFFIXES = List.of(".localhost", ".local", ".internal", ".home.arpa");

	static UrlPolicy publicWeb() {
		return new UrlPolicy(InetAddressFilter.externalAddresses(), port -> port == 80 || port == 443);
	}

	/**
	 * @return the url, without its fragment, if it's one we'll fetch
	 */
	URI check(URI url) throws WebPageRejectedException {
		var scheme = url.getScheme() == null ? null : url.getScheme().toLowerCase(Locale.ROOT);
		if (!url.isAbsolute() || !SCHEMES.contains(scheme))
			throw refused("only http and https urls are fetched");
		if (url.getRawUserInfo() != null)
			throw refused("a url with credentials in it is not fetched");
		var host = url.getHost();
		if (host == null || host.isBlank())
			throw refused("the url has no host we can read");
		if (url.getPort() != -1 && !this.ports.test(url.getPort()))
			throw refused("port " + url.getPort() + " is not fetched");
		var name = host.toLowerCase(Locale.ROOT);
		if (name.endsWith("."))
			name = name.substring(0, name.length() - 1);
		if (!isAddressLiteral(name)) {
			// a single label (localhost, api, rabbitmq) names something on this machine
			// or in the cluster, never a site
			if (!name.contains("."))
				throw refused("[" + host + "] is not a public host name");
			for (var suffix : PRIVATE_SUFFIXES)
				if (name.endsWith(suffix))
					throw refused("[" + host + "] is not a public host name");
		}
		try {
			return new URI(url.getScheme(), url.getAuthority(), url.getPath(), url.getQuery(), null);
		}
		catch (URISyntaxException e) {
			throw refused("the url can't be read: " + e.getMessage());
		}
	}

	private static boolean isAddressLiteral(String host) {
		return host.startsWith("[") || host.chars().allMatch(c -> c == '.' || Character.isDigit(c));
	}

	private static WebPageRejectedException refused(String message) {
		return new WebPageRejectedException(Rejection.ADDRESS, message);
	}

}
