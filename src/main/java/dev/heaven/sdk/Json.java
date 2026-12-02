package dev.heaven.sdk;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

/**
 * JSON through Jackson, as plain values: an object is a {@code Map<String,
 * Object>} in order, an array a {@code List<Object>}, a whole number an
 * {@code Integer}, {@code Long} or {@code BigInteger} by its size (never
 * rounded), any other number a {@code BigDecimal}, and strings, booleans and
 * null as themselves.
 */
final class Json {
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .build();

    private Json() {}

    /** The value in {@code text}; IllegalArgumentException when it is not one JSON value. */
    static Object parse(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not JSON: " + e.getOriginalMessage(), e);
        }
    }

    /** {@code value} (maps, lists, strings, numbers, booleans and null) as JSON text. */
    static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot write it as JSON: " + e.getOriginalMessage(), e);
        }
    }
}
