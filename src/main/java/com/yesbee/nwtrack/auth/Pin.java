package com.yesbee.nwtrack.auth;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.ReportAsSingleViolation;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import static java.lang.annotation.ElementType.*;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import tools.jackson.databind.annotation.JsonDeserialize;

@Target({FIELD, PARAMETER, RECORD_COMPONENT, ANNOTATION_TYPE})
@Retention(RUNTIME)
@Constraint(validatedBy = {})
@NotNull
@Pattern(regexp = "[0-9]{4}")
@ReportAsSingleViolation
@JacksonAnnotationsInside
@JsonDeserialize(using = PinDeserializer.class)
@io.swagger.v3.oas.annotations.media.Schema(type = "string", pattern = "[0-9]{4}", minLength = 4, maxLength = 4,
        description = "Exactly four ASCII digits, including leading zeros. Send as a JSON string.")
public @interface Pin {
    String message() default "Enter exactly four numeric digits.";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}
