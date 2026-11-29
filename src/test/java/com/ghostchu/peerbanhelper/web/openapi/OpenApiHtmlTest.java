package com.ghostchu.peerbanhelper.web.openapi;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiHtmlTest {
    @Test
    void embedsTheSpecificationSafelyWithThePackagedRenderer() {
        var document = new JsonObject();
        document.addProperty("openapi", "3.1.0");
        document.addProperty("description", "</script><script>shouldNotRun()</script>");
        String html = OpenApiHtml.render(document);

        String startTag = "<script type=\"application/json\" id=\"openapi-spec\">";
        int start = html.indexOf(startTag);
        assertTrue(start >= 0);
        int payloadStart = start + startTag.length();
        String embedded = html.substring(payloadStart, html.indexOf("</script>", payloadStart));
        assertEquals(document, JsonParser.parseString(embedded));

        assertFalse(html.contains(document.get("description").getAsString()));
        assertFalse(html.contains("<script src="));
        assertTrue(html.contains("SwaggerUIBundle"));
        assertTrue(html.contains("supportedSubmitMethods: []"));
    }
}
