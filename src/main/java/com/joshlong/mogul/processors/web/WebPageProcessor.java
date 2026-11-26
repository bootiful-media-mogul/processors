package com.joshlong.mogul.processors.web;

import com.joshlong.mogul.processors.Processor;
import com.joshlong.mogul.processors.ProcessorRequest;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;

/**
 * reads a web page so that the api can summarize it, and is the only part of mogul that
 * ever touches the page. the url is somebody's; the page is anybody's. so this is where
 * the untrusted bytes stop: the {@link UrlPolicy} decides where we may connect, the
 * {@link WebPageFetcher} gets at most a couple of megabytes of something that says it's
 * html, and {@link WebPageText} checks that it is, and makes plain text of it. the reply
 * carries that text and the page's title, or why the page was refused, and never any
 * markup.
 * <p>
 * like the other processors, it knows nothing about notes: a url comes in, text goes out.
 */
@Component(WebPageProcessor.PROCESSOR_ID)
@ImportRuntimeHints(WebPageProcessor.Hints.class)
class WebPageProcessor implements Processor, DisposableBean {

	/**
	 * also the bean name, which is what the api addresses its requests to.
	 */
	public static final String PROCESSOR_ID = "webPageProcessor";

	static class Hints implements RuntimeHintsRegistrar {

		@Override
		public void registerHints(RuntimeHints hints, @Nullable ClassLoader classLoader) {
			// the http client checks certificate host names against the public suffix
			// list, which it loads from its jar
			hints.resources().registerPattern("org/publicsuffix/list/effective_tld_names.dat");
			hints.resources().registerPattern("org/apache/hc/client5/version.properties");
		}

	}

	private final Logger log = LoggerFactory.getLogger(getClass());

	private final WebPageFetcher fetcher;

	WebPageProcessor() {
		this(UrlPolicy.publicWeb());
	}

	WebPageProcessor(UrlPolicy policy) {
		this.fetcher = new WebPageFetcher(policy);
	}

	@Override
	public Map<String, Object> process(ProcessorRequest request) throws Exception {
		var url = request.context().get(WebPage.URL);
		Assert.state(url instanceof String s && StringUtils.hasText(s),
				() -> "the request context must carry a '" + WebPage.URL + "'");
		try {
			var uri = parse((String) url);
			var fetched = this.fetcher.fetch(uri);
			var page = WebPageText.extract(fetched.body(), fetched.charset(), fetched.url());
			this.log.info("read [{}]: {} characters of text{}", where(fetched.url()), page.text().length(),
					fetched.truncated() || page.truncated() ? ", truncated" : "");
			return Map.of(WebPage.TITLE, page.title(), WebPage.TEXT, page.text(), WebPage.TRUNCATED,
					fetched.truncated() || page.truncated());
		} //
		catch (WebPageRejectedException e) {
			this.log.info("won't read [{}]: {} ({})", where(url), e.rejection().code(), e.getMessage());
			return Map.of(WebPage.REJECTION, e.rejection().code());
		}
	}

	private static URI parse(String url) throws WebPageRejectedException {
		try {
			return new URI(url.strip());
		} //
		catch (URISyntaxException e) {
			throw new WebPageRejectedException(WebPageRejectedException.Rejection.ADDRESS,
					"the url can't be read: " + e.getMessage());
		}
	}

	/** where a page is, for the logs: a query string can carry things that aren't ours */
	private static String where(Object url) {
		return String.valueOf(url).replaceAll("[?#].*", "");
	}

	@Override
	public void destroy() throws Exception {
		this.fetcher.close();
	}

}
