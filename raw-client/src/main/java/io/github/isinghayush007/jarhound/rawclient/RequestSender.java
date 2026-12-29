package io.github.isinghayush007.jarhound.rawclient;

import tools.jackson.databind.JsonNode;

/** Sends one JSON-RPC request and returns the response's {@code result} object. */
@FunctionalInterface
public interface RequestSender {

    JsonNode send(JsonNode request);
}
