package com.yesbee.nwtrack.auth;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Reject JSON numbers instead of silently losing leading zeros through coercion. */
public final class PinDeserializer extends ValueDeserializer<String> {
    @Override public String deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(String.class, "PIN must be a four-digit JSON string.");
        }
        return parser.getString();
    }
}
