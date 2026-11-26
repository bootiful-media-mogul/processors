package com.joshlong.mogul.processors.web;

import com.joshlong.mogul.processors.web.WebPageRejectedException.Rejection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.Charset;

/**
 * makes plain text of a fetched page, once it's sure it is a page: the bytes have to look
 * like html, not just be labelled html.
 * <p>
 * jsoup only parses. it runs no script, applies no stylesheet, and loads no image, frame
 * or anything else the page points at. what comes out is text, cleaned of the characters
 * people use to hide things from a reader, so the api never sees any markup at all.
 * <p>
 * what's kept is what someone reading the page would see: no scripts or styles, no
 * navigation, forms or footers, and nothing the page hides with {@code hidden},
 * {@code aria-hidden} or an inline {@code display: none}. text a reader can't see is
 * where instructions meant for a model rather than a person tend to go.
 */
abstract class WebPageText {

	static final int MAX_CHARS = 30_000;

	static final int MAX_TITLE_CHARS = 300;

	private static final String NOT_CONTENT = String.join(",", "script", "style", "noscript", "template", "iframe",
			"frame", "frameset", "object", "embed", "applet", "svg", "math", "canvas", "video", "audio", "picture",
			"source", "track", "map", "link", "meta", "base", "nav", "aside", "footer", "form", "button", "input",
			"select", "textarea", "label", "dialog", "menu");

	private static final String HIDDEN = "[hidden], [aria-hidden=true], "
			+ "[style~=(?i)(display\\s*:\\s*none|visibility\\s*:\\s*hidden)]";

	private static final String NAVIGATION = "[role=navigation], [role=menu], [role=menubar], [role=tablist], "
			+ "[role=toolbar], [role=search]";

	// a list or table this much link text, with at least this many links, is a menu
	private static final double LINK_DENSITY = 0.8;

	private static final int MIN_MENU_LINKS = 5;

	// a candidate for 'the article' has to have at least this much text to be preferred
	// to the whole body
	private static final int MIN_MAIN_CHARS = 500;

	record Extracted(String title, String text, boolean truncated) {
	}

	static Extracted extract(byte[] body, Charset charset, URI url) throws WebPageRejectedException {
		sniff(body);
		var document = parse(body, charset, url);
		var title = title(document);
		document.select(NOT_CONTENT).remove();
		document.select(HIDDEN).remove();
		document.select(NAVIGATION).remove();
		removeMenus(document);
		var text = clean(text(mainContent(document)));
		if (text.isBlank())
			throw new WebPageRejectedException(Rejection.EMPTY, "there's no readable text on the page");
		var truncated = text.length() > MAX_CHARS;
		return new Extracted(truncate(title, MAX_TITLE_CHARS), truncate(text, MAX_CHARS), truncated);
	}

	/**
	 * html starts with markup, perhaps after a byte order mark and some whitespace, and
	 * never has a nul in it. this is what rules out a pdf, an image or an executable
	 * that's been labelled {@code text/html}.
	 */
	static void sniff(byte[] body) throws WebPageRejectedException {
		var start = 0;
		if (body.length >= 3 && (body[0] & 0xff) == 0xef && (body[1] & 0xff) == 0xbb && (body[2] & 0xff) == 0xbf)
			start = 3;
		while (start < body.length && isAsciiWhitespace(body[start]))
			start++;
		if (start == body.length)
			throw new WebPageRejectedException(Rejection.EMPTY, "the page is empty");
		if (body[start] != '<')
			throw new WebPageRejectedException(Rejection.NOT_HTML, "the page doesn't start with markup");
		for (var b : body)
			if (b == 0)
				throw new WebPageRejectedException(Rejection.NOT_HTML, "the page has binary content in it");
	}

	private static boolean isAsciiWhitespace(byte b) {
		return b == ' ' || b == '\t' || b == '\n' || b == '\r' || b == '\f';
	}

	private static Document parse(byte[] body, Charset charset, URI url) {
		try {
			// with no charset, jsoup reads it from the byte order mark or a meta tag
			return Jsoup.parse(new ByteArrayInputStream(body), charset == null ? null : charset.name(), url.toString());
		} //
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static String title(Document document) {
		var title = document.title();
		if (title.isBlank()) {
			var og = document.selectFirst("meta[property=og:title]");
			title = og == null ? "" : og.attr("content");
		}
		return clean(title).replace('\n', ' ').strip();
	}

	/**
	 * lists and tables that are almost all links: a site's menus, a wiki's list of the
	 * languages an article is in. they're usually hidden by a stylesheet, which a parser
	 * can't apply, and they'd use up the text before the article starts.
	 */
	private static void removeMenus(Document document) {
		for (var candidate : document.select("ul, ol, table")) {
			// it went with a menu around it
			if (candidate.ownerDocument() == null)
				continue;
			var links = candidate.select("a");
			if (links.size() < MIN_MENU_LINKS)
				continue;
			var textLength = candidate.text().length();
			var linkTextLength = 0;
			for (var link : links)
				linkTextLength += link.text().length();
			if (textLength > 0 && linkTextLength >= textLength * LINK_DENSITY)
				candidate.remove();
		}
	}

	/**
	 * the page's {@code main}, or its longest {@code article}, if either has enough in it
	 * to be the page's point; otherwise the whole body.
	 */
	private static Element mainContent(Document document) {
		Element best = null;
		var bestLength = 0;
		for (var candidate : document.select("main, [role=main], article")) {
			var length = candidate.text().length();
			if (length > bestLength) {
				best = candidate;
				bestLength = length;
			}
		}
		return best != null && bestLength >= MIN_MAIN_CHARS ? best : document.body();
	}

	/** the element's text, with a line for each block */
	static String text(Element root) {
		var out = new StringBuilder();
		NodeTraversor.traverse(new NodeVisitor() {

			@Override
			public void head(Node node, int depth) {
				if (node instanceof TextNode textNode)
					append(out, textNode.text());
				else if (node instanceof Element element && (element.isBlock() || element.normalName().equals("br")))
					newline(out);
			}

			@Override
			public void tail(Node node, int depth) {
				if (node instanceof Element element && element.isBlock())
					newline(out);
			}

		}, root);
		var lines = new StringBuilder();
		for (var line : out.toString().split("\n")) {
			var stripped = line.strip();
			if (!stripped.isEmpty())
				lines.append(lines.isEmpty() ? "" : "\n").append(stripped);
		}
		return lines.toString();
	}

	private static void append(StringBuilder out, String text) {
		if (text.isEmpty())
			return;
		var last = out.isEmpty() ? '\n' : out.charAt(out.length() - 1);
		out.append(Character.isWhitespace(last) ? text.stripLeading() : text);
	}

	private static void newline(StringBuilder out) {
		if (!out.isEmpty() && out.charAt(out.length() - 1) != '\n')
			out.append('\n');
	}

	/**
	 * drops control and format characters (except newlines), private-use and unassigned
	 * code points. format characters are where hidden text lives: zero-width spaces,
	 * bidirectional overrides, and the 'tag' characters that render as nothing at all.
	 */
	static String clean(String text) {
		var out = new StringBuilder(text.length());
		text.codePoints().forEach(codePoint -> {
			if (codePoint == '\n')
				out.append('\n');
			else if (codePoint == '\t')
				out.append(' ');
			else {
				var type = Character.getType(codePoint);
				var invisible = type == Character.CONTROL || type == Character.FORMAT || type == Character.PRIVATE_USE
						|| type == Character.SURROGATE || type == Character.UNASSIGNED;
				if (!invisible)
					out.appendCodePoint(codePoint);
			}
		});
		return out.toString();
	}

	private static String truncate(String text, int max) {
		if (text.length() <= max)
			return text;
		var end = Character.isLowSurrogate(text.charAt(max)) ? max - 1 : max;
		return text.substring(0, end);
	}

}
