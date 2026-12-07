package com.yesbee.nwtrack.auth;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class CredentialInputValidator implements ConstraintValidator<CredentialInput, String> {
    private final CredentialPolicyService policy;
    public CredentialInputValidator(CredentialPolicyService policy) { this.policy = policy; }

    @Override public boolean isValid(String value, ConstraintValidatorContext context) {
        String error = policy.validationError(value);
        if (error == null) return true;
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate(error).addConstraintViolation();
        return false;
    }
}
