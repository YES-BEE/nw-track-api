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
@Constraint(validatedBy = NewCredentialValidator.class)
@JacksonAnnotationsInside
@JsonDeserialize(using = CredentialStringDeserializer.class)
@Schema(type = "string", description = "Must satisfy the active credential-policy endpoint's enrollment rules. PIN is the default.")
public @interface NewCredential {
    String message() default "Credential does not satisfy the active policy.";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}
