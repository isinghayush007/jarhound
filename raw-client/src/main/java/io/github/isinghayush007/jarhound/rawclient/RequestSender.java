package io.github.isinghayush007.jarhound.rawclient;

import java.util.concurrent.CompletableFuture;
import tools.jackson.databind.JsonNode;

/** Sends one JSON-RPC request and returns the response's {@code result} object. */
@FunctionalInterface
public interface RequestSender {

    JsonNode send(JsonNode request);

    /** Sends a request whose answer may never come, such as {@code subscriptions/listen}, and returns its answer future. */
    default CompletableFuture<JsonNode> sendAsync(JsonNode request) {
        throw new UnsupportedOperationException("This sender cannot open a streaming request");
    }
}
