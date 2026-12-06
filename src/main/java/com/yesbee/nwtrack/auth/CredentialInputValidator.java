package com.yesbee.nwtrack.auth;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class CredentialInputValidator implements ConstraintValidator<CredentialInput, String> {
    @Override public boolean isValid(String value, ConstraintValidatorContext context) {
        return CredentialPolicyService.validInput(value);
    }
}
