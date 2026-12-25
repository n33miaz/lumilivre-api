package br.com.lumilivre.api.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import br.com.lumilivre.api.exception.custom.BusinessRuleException;

class TextUtilsTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\t\n"})
    void blankIsAbsent(String value) {
        assertThat(TextUtils.blankToNull(value)).isNull();
    }

    @Test
    void textLosesOnlyTheOuterSpaces() {
        assertThat(TextUtils.blankToNull("  Ada Lovelace ")).isEqualTo("Ada Lovelace");
    }

    @Test
    void aStateCodeHasTwoUpperCaseLetters() {
        assertThat(TextUtils.stateCode(" sp ")).isEqualTo("SP");
        assertThat(TextUtils.stateCode(" ")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"S", "SPX", "S1", "Somewhere"})
    void anotherStateCodeIsRefused(String value) {
        assertThatExceptionOfType(BusinessRuleException.class).isThrownBy(() -> TextUtils.stateCode(value))
                .satisfies(error -> {
                    assertThat(error.getMessageKey()).isEqualTo("reader.form.error.state-code.invalid");
                    assertThat(error.getMessageArgs()).containsExactly(value);
                });
    }
}
