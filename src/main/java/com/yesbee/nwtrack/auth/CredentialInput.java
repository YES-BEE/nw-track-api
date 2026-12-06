package com.yesbee.nwtrack.auth;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import tools.jackson.databind.annotation.JsonDeserialize;

import static java.lang.annotation.ElementType.*;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

@Target({FIELD, PARAMETER, RECORD_COMPONENT})
@Retention(RUNTIME)
@Constraint(validatedBy = CredentialInputValidator.class)
@JacksonAnnotationsInside
@JsonDeserialize(using = CredentialStringDeserializer.class)
@Schema(type = "string", description = "Exact existing credential string. Active enrollment rules do not restrict login or current credentials during policy transitions.")
public @interface CredentialInput {
    String message() default "Enter a nonblank credential of at most 1024 characters.";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}
