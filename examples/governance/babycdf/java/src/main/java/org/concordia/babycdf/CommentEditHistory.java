// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read-only edit history of edited issue comments, from GitHub GraphQL
 * {@code IssueComment.userContentEdits}, paginated to the end. Each edited comment yields
 * {@code {"complete":true,"bodies":[newest..original]}} or {@code {"complete":false}}; nothing
 * here decides eligibility.
 */
final class CommentEditHistory {
    @FunctionalInterface interface Transport { byte[] post(byte[] request) throws IOException; }

    static final int MAX_PAGES = 20;
    static final int RETAINED_EDITS = 100;
    static final String QUERY = "query($id:ID!,$after:String){node(id:$id){__typename ... on IssueComment{databaseId includesCreatedEdit "
            + "userContentEdits(first:100,after:$after){totalCount pageInfo{hasNextPage endCursor} nodes{diff deletedAt}}}}}";

    private final Transport transport;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, JsonNode> cache = new LinkedHashMap<>();

    CommentEditHistory(Transport transport) { this.transport = transport; }

    static boolean edited(JsonNode comment) {
        return !comment.path("created_at").asText("").equals(comment.path("updated_at").asText(""));
    }

    /** One entry per edited comment, keyed by REST comment id; unedited comments are absent. */
    synchronized ObjectNode capture(JsonNode comments) {
        var out = json.createObjectNode();
        if (comments == null || !comments.isArray()) return out;
        for (var comment : comments) if (edited(comment)) out.set(comment.path("id").asText(""), entry(comment));
        return out;
    }

    private JsonNode entry(JsonNode comment) {
        String key = comment.path("node_id").asText("") + "@" + comment.path("updated_at").asText("");
        var cached = cache.get(key);
        if (cached != null) return cached;
        JsonNode result;
        try { result = fetch(comment.path("node_id").asText(""), comment.path("id")); }
        catch (IOException | RuntimeException unavailable) { return failed(); }
        if (result.path("complete").asBoolean(false)) {
            if (cache.size() >= 1000) cache.remove(cache.keySet().iterator().next());
            cache.put(key, result);
        }
        return result;
    }

    private ObjectNode incomplete() { return json.createObjectNode().put("complete", false); }
    private ObjectNode failed() { return incomplete().put("failed", true); }

    /** True only when every edited comment's history is complete. */
    static boolean retrieved(JsonNode edits) {
        if (edits == null || !edits.isObject()) return false;
        for (var entry : edits) if (!entry.path("complete").isBoolean() || !entry.path("complete").booleanValue()) return false;
        return true;
    }

    /** True when some edited comment's history could not be read because of a transport or API failure. */
    static boolean failed(JsonNode edits) {
        if (edits == null || !edits.isObject()) return true;
        for (var entry : edits) if (entry.path("failed").asBoolean(false)) return true;
        return false;
    }

    private JsonNode fetch(String node, JsonNode id) throws IOException {
        if (transport == null || node.isEmpty() || !id.isIntegralNumber() || !id.canConvertToLong()) return incomplete();
        var bodies = json.createArrayNode();
        String after = null;
        long total = -1;
        for (int page = 0; page < MAX_PAGES; page++) {
            var variables = json.createObjectNode().put("id", node);
            if (after == null) variables.putNull("after"); else variables.put("after", after);
            var request = json.createObjectNode().put("query", QUERY);
            request.set("variables", variables);
            var response = json.readTree(transport.post(json.writeValueAsBytes(request)));
            if (response == null || response.has("errors")) return failed();
            var target = response.path("data").path("node");
            if (!target.path("__typename").asText("").equals("IssueComment")
                    || !target.path("databaseId").isIntegralNumber()
                    || target.path("databaseId").asLong() != id.asLong()
                    || !target.path("includesCreatedEdit").isBoolean()
                    || !target.path("includesCreatedEdit").booleanValue()) return incomplete();
            var edits = target.path("userContentEdits");
            var count = edits.path("totalCount");
            if (!count.isIntegralNumber() || count.asLong() < 0 || (total >= 0 && count.asLong() != total)
                    || count.asLong() >= RETAINED_EDITS || !edits.path("nodes").isArray()) return incomplete();
            total = count.asLong();
            for (var edit : edits.path("nodes")) {
                if (!edit.path("deletedAt").isNull() && !edit.path("deletedAt").isMissingNode()) return incomplete();
                if (!edit.path("diff").isTextual()) return incomplete();
                bodies.add(edit.path("diff").textValue());
            }
            var more = edits.path("pageInfo").path("hasNextPage");
            if (!more.isBoolean()) return incomplete();
            if (!more.booleanValue()) {
                if (bodies.size() != total) return incomplete();
                var out = json.createObjectNode().put("complete", true);
                out.set("bodies", bodies);
                return out;
            }
            String next = edits.path("pageInfo").path("endCursor").asText("");
            if (next.isEmpty() || next.equals(after)) return incomplete();
            after = next;
        }
        return incomplete();
    }
}
