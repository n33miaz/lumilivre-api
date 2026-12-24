package br.com.lumilivre.api.utils;

public final class TextUtils {

    private TextUtils() {
    }

    /**
     * Texto sem espaços nas pontas, ou {@code null} quando não sobra nada: os
     * índices únicos e as restrições do banco só dispensam o valor nulo.
     */
    public static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
