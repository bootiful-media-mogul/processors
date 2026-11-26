package com.joshlong.mogul.processors.web;

/**
 * the wire contract for {@link WebPageProcessor}. the api writes the url into the request
 * context and reads the rest back off the reply; it has its own copy of these names
 * because the two modules are separately deployed and share no code.
 * <p>
 * a reply carries either the page's title and text, or a {@link #REJECTION} saying why
 * the page wasn't read. it never carries the page's markup.
 */
abstract class WebPage {

	// what the api sends us
	static final String URL = "url";

	// what we send back
	static final String TITLE = "pageTitle";

	static final String TEXT = "pageText";

	static final String TRUNCATED = "pageTruncated";

	/**
	 * one of the {@link WebPageRejectedException.Rejection#code() codes}, when the page
	 * was refused rather than read.
	 */
	static final String REJECTION = "pageRejection";

}
