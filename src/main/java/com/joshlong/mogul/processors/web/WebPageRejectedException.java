package com.joshlong.mogul.processors.web;

/**
 * a page we decided not to read. that's an answer, not a failure: the processor replies
 * with the {@link Rejection#code() code} and the api tells the mogul why there's no
 * summary. anything else that goes wrong (a timeout, a reset connection) is a failure,
 * and goes back as one.
 */
class WebPageRejectedException extends Exception {

	enum Rejection {

		/**
		 * not an http(s) url on a usual port, or the host isn't on the public internet
		 */
		ADDRESS("address"),

		/**
		 * the server won't let us have it: 401, 403, 407, 429 or 451. usually a site that
		 * keeps automated readers out
		 */
		BLOCKED("blocked"),

		/** there's no page there: 404 or 410 */
		NOT_FOUND("not-found"),

		/** the server failed: a 5xx */
		SERVER_ERROR("server-error"),

		/** any other answer that isn't a 2xx */
		STATUS("status"),

		/** too many redirects, or one we couldn't follow */
		REDIRECTS("redirects"),

		/** the server didn't say it was sending html */
		CONTENT_TYPE("content-type"),

		/** compressed, though we asked for it not to be */
		ENCODING("encoding"),

		/** said it was html, but the bytes aren't */
		NOT_HTML("not-html"),

		/** html, but with no readable text in it */
		EMPTY("empty");

		private final String code;

		Rejection(String code) {
			this.code = code;
		}

		/** what a status that isn't a 2xx or a redirect we follow says about the page */
		static Rejection forStatus(int status) {
			return switch (status) {
				case 401, 403, 407, 429, 451 -> BLOCKED;
				case 404, 410 -> NOT_FOUND;
				default -> status >= 500 ? SERVER_ERROR : STATUS;
			};
		}

		String code() {
			return this.code;
		}

	}

	private final Rejection rejection;

	WebPageRejectedException(Rejection rejection, String message) {
		super(message);
		this.rejection = rejection;
	}

	Rejection rejection() {
		return this.rejection;
	}

}
