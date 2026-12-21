package com.northstar.integrations.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.JsonNode;

/**
 * A location pin as the text its message is stored with (step 4.5b, integration-specs.md section 2, A location pin's
 * body): the pin's name, then its address, when it has them, then its coordinates to {@value #DECIMALS} decimals, e.g.
 * {@code Taj Lands End, Bandra West, Mumbai (19.04294, 72.81924)}. The place is the client's: never logged.
 */
final class WhatsAppLocation {

    /** The longest body, in characters (Unicode code points): the name and address are cut, never the coordinates. */
    static final int MAX_BODY = 500;

    /** About a metre. */
    static final int DECIMALS = 5;

    private static final BigDecimal MAX_LATITUDE = BigDecimal.valueOf(90);
    private static final BigDecimal MAX_LONGITUDE = BigDecimal.valueOf(180);

    private WhatsAppLocation() {}

    /** The body of a webhook message's {@code location} object, or null for one with nothing usable. */
    static String body(JsonNode location) {
        String place = place(clean(location.path("name")), clean(location.path("address")));
        String coordinates = coordinates(location);
        if (coordinates == null) return place == null ? null : cut(place, MAX_BODY);
        if (place == null) return coordinates;
        return cut(place, MAX_BODY - 1 - coordinates.length()) + " " + coordinates;
    }

    /** The name, then the address, which is not repeated when it begins with the name. */
    private static String place(String name, String address) {
        List<String> parts = new ArrayList<>();
        boolean repeated = name != null
                && address != null
                && address.toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT));
        if (name != null && !repeated) parts.add(name);
        if (address != null) parts.add(address);
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static String coordinates(JsonNode location) {
        BigDecimal latitude = degrees(location.path("latitude"), MAX_LATITUDE);
        BigDecimal longitude = degrees(location.path("longitude"), MAX_LONGITUDE);
        if (latitude == null || longitude == null) return null;
        return "(" + latitude.toPlainString() + ", " + longitude.toPlainString() + ")";
    }

    /** A number of degrees no further from zero than the most there are, to {@value #DECIMALS} decimals; else null. */
    private static BigDecimal degrees(JsonNode node, BigDecimal most) {
        if (!node.isNumber()) return null;
        BigDecimal value;
        try {
            value = node.decimalValue();
        } catch (RuntimeException e) {
            return null; // not a finite number; the exception quotes it, so it goes nowhere
        }
        return value.abs().compareTo(most) > 0 ? null : value.setScale(DECIMALS, RoundingMode.HALF_UP);
    }

    /** One line: runs of white space, control and invisible format characters are one space; null for nothing left. */
    private static String clean(JsonNode node) {
        if (!node.isString()) return null;
        String text = node.stringValue().replaceAll("[\\s\\p{Z}\\p{Cc}]+", " ").strip();
        return text.isEmpty() ? null : text;
    }

    private static String cut(String text, int most) {
        if (text.codePointCount(0, text.length()) <= most) return text;
        return text.substring(0, text.offsetByCodePoints(0, most)).strip();
    }
}
