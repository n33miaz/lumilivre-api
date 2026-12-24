package br.com.lumilivre.api.utils;

import java.util.Locale;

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

    /**
     * Antes do banco, que só aceita duas letras maiúsculas e responderia com um erro 500.
     *
     * @throws IllegalArgumentException quando o valor informado não tem duas letras
     */
    public static String stateCode(String value) {
        String code = blankToNull(value);
        if (code == null) {
            return null;
        }
        code = code.toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z]{2}")) {
            throw new IllegalArgumentException("stateCode must have two letters");
        }
        return code;
    }
}
