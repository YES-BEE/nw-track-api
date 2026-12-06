package com.yesbee.nwtrack.auth;

import com.yesbee.nwtrack.users.UserController;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class PinContractTest {
    @Test void givenNonPinCredentialsWhenValidatingAnyCredentialCommandThenTheyAreRejected() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            for (String invalid : List.of("123", "12345", "abcd", " 1234", "1234 ", "１２３４", "12\n3")) {
                assertThat(validator.validate(new AuthController.LoginRequest("operator", invalid, "PAD"))).isNotEmpty();
                assertThat(validator.validate(new SessionController.PasswordChange("0123", invalid))).isNotEmpty();
                assertThat(validator.validate(new UserController.PasswordReset(invalid))).isNotEmpty();
                assertThat(validator.validate(new UserController.CreateUser("operator", "Operator", invalid, "NW", List.of(), null))).isNotEmpty();
            }
            assertThat(validator.validate(new AuthController.LoginRequest("operator", "0123", "PAD"))).isEmpty();
        }
    }
}
