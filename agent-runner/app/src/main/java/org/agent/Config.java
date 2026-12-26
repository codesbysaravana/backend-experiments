package org.agent;

import io.github.cdimascio.dotenv.Dotenv;

public final class Config {
    private static final Dotenv DOTENV = Dotenv.configure().directory("..").ignoreIfMissing().load();

    private Config() {}

    public static String get(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? DOTENV.get(name) : value;
    }

    public static String get(String name, String fallback) {
        String value = get(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
