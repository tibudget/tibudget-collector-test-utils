package com.tibudget.test.simulator;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HttpResponsePreviewTest {
    @Test
    void translatesThePreviewWithoutChangingCapturedHtml() {
        String html = "<html><head><title>Original title</title></head><body></body></html>";
        var french = Jsoup.parse(HttpResponsePreview.render(html + "\n" + InterceptorNetworkInspector.TRUNCATION_NOTICE, new SimulatorMessages(java.util.Locale.FRANCE)));
        assertEquals("Titre de la page : Original title", french.selectFirst("#page-title").text());
        assertEquals("[aperçu limité à 8 Mio]", french.selectFirst("#truncation-notice").text());
        assertTrue(french.body().text().contains("Le contenu HTML capturé est vide"));
        assertEquals("Original title", Jsoup.parse(french.selectFirst("iframe").attr("srcdoc")).title());

        var english = Jsoup.parse(HttpResponsePreview.render(html, new SimulatorMessages(java.util.Locale.ENGLISH)));
        assertEquals("Page title: Original title", english.selectFirst("#page-title").text());
        assertTrue(english.body().text().contains("HTML body is empty"));
    }

    @Test
    void detectsHtmlWithoutTreatingJsonAsHtml() {
        assertTrue(HttpResponsePreview.isHtml("Content-Type: text/html; charset=UTF-8", "<div>Hello</div>"));
        assertTrue(HttpResponsePreview.isHtml("content-type: application/xhtml+xml", "<div>Hello</div>"));
        assertTrue(HttpResponsePreview.isHtml("", "  <!doctype html><html></html>"));
        assertFalse(HttpResponsePreview.isHtml("Content-Type: application/json", "{\"html\":\"<html></html>\"}"));
        assertFalse(HttpResponsePreview.isHtml("", "Waiting for response…"));
    }

    @Test
    void preservesVisibleContentAndInlineStylesInsideAnIsolatedFrame() {
        var page = Jsoup.parse(renderEnglish("<html><head><style>h1{color:red}</style></head><body><h1>Sign in</h1><input placeholder='Email'></body></html>"));
        var frame = page.selectFirst("iframe");
        assertNotNull(frame);
        assertTrue(frame.hasAttr("sandbox"));
        assertEquals("", frame.attr("sandbox"));
        var snapshot = Jsoup.parse(frame.attr("srcdoc"));
        assertEquals("Sign in", snapshot.selectFirst("h1").text());
        assertEquals("Email", snapshot.selectFirst("input").attr("placeholder"));
        assertTrue(snapshot.selectFirst("style").data().contains("color:red"));
        assertTrue(snapshot.head().children().first().attr("content").contains("default-src 'none'"));
    }

    @Test
    void disablesScriptsNavigationAndExternalLoadsWithoutEscapingTheFrame() {
        String html = "<meta http-equiv='refresh' content='0;url=https://example.test'><base href='file:///tmp/'>"
                + "<link rel='stylesheet' href='https://example.test/style.css'><script>fetch('https://example.test')</script>"
                + "<iframe src='https://example.test'></iframe><form action='https://example.test'><input></form>"
                + "<a href='https://example.test' onclick='alert(1)'>Help</a><img src='https://example.test/image'>";
        var outer = Jsoup.parse(renderEnglish(html));
        assertEquals(1, outer.select("iframe").size());
        var snapshot = Jsoup.parse(outer.selectFirst("iframe").attr("srcdoc"));
        assertTrue(snapshot.select("script,iframe,base,link,[onclick],[href],[action]").isEmpty());
        assertEquals(1, snapshot.select("meta[http-equiv]").size());
        assertTrue(snapshot.selectFirst("meta[http-equiv]").attr("content").contains("img-src data:"));
        assertEquals("Help", snapshot.selectFirst("a").text());
    }
    @Test
    void showsTheTitleEvenWhenTheBodyIsEmpty() {
        String html = "<html><head><title>Netflix sign-in</title></head><body></body></html>";
        var preview = Jsoup.parse(renderEnglish(html));
        assertEquals("Netflix sign-in", HttpResponsePreview.pageTitle(html));
        assertEquals("Page title: Netflix sign-in", preview.selectFirst("#page-title").text());
        assertTrue(preview.body().text().contains("HTML body is empty"));
    }

    @Test
    void formatsJsonAndKeepsNullsAndEscapedHtmlReadable() {
        String formatted = HttpResponsePreview.formattedJson("{\"items\":[1,2],\"value\":null,\"html\":\"<b>Hello</b>\"}");
        assertNotNull(formatted);
        assertTrue(formatted.contains("\n"));
        assertTrue(formatted.contains("\"value\": null"));
        assertTrue(formatted.contains("<b>Hello</b>"));
        assertEquals(com.google.gson.JsonParser.parseString("{\"items\":[1,2],\"value\":null,\"html\":\"<b>Hello</b>\"}"), com.google.gson.JsonParser.parseString(formatted));
    }

    @Test
    void rejectsMalformedOrTruncatedJson() {
        assertNull(HttpResponsePreview.formattedJson("{\"value\":"));
        assertNull(HttpResponsePreview.formattedJson("{\"value\":1} trailing text"));
        assertNull(HttpResponsePreview.formattedJson("<html></html>"));
        assertNull(HttpResponsePreview.formattedJson(""));
    }

    @Test
    void opensOnlyGetWebUrlsWithoutMaskedSecrets() {
        assertTrue(HttpResponsePreview.canOpenUrl("GET", "https://www.netflix.com/login?locale=fr"));
        assertFalse(HttpResponsePreview.canOpenUrl("POST", "https://www.netflix.com/graphql"));
        assertFalse(HttpResponsePreview.canOpenUrl("GET", "file:///tmp/private.html"));
        assertFalse(HttpResponsePreview.canOpenUrl("GET", "https://example.test/?token=%5Bhidden%5D"));
        assertFalse(HttpResponsePreview.canOpenUrl("GET", "https://example.test/?token=[hidden]"));
        assertFalse(HttpResponsePreview.canOpenUrl("GET", "not a URL"));
    }

    @Test
    void showsTruncationNoticeOnlyForTruncatedResponses() {
        String html = "<html><head><title>Page</title></head><body>Hello</body></html>";
        var complete = Jsoup.parse(renderEnglish(html));
        assertTrue(complete.select("#truncation-notice").isEmpty());
        assertFalse(complete.body().text().contains("truncated"));
        var truncated = Jsoup.parse(renderEnglish(html + "\n" + InterceptorNetworkInspector.TRUNCATION_NOTICE));
        assertEquals(InterceptorNetworkInspector.TRUNCATION_NOTICE, truncated.selectFirst("#truncation-notice").text());
        assertFalse(truncated.selectFirst("iframe").attr("srcdoc").contains(InterceptorNetworkInspector.TRUNCATION_NOTICE));
    }

    private static String renderEnglish(String body) {
        return HttpResponsePreview.render(body, new SimulatorMessages(java.util.Locale.ENGLISH));
    }

}
