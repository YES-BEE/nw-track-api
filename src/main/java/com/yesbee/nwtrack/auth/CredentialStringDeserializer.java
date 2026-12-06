package com.yesbee.nwtrack.auth;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Credentials are exact strings; never coerce numbers or normalize whitespace. */
public final class CredentialStringDeserializer extends ValueDeserializer<String> {
    @Override public String deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(String.class, "Credential must be a JSON string.");
        }
        return parser.getString();
    }
}
