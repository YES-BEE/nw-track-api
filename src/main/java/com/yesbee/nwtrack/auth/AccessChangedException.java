package com.yesbee.nwtrack.auth;

import org.springframework.security.core.AuthenticationException;

public class AccessChangedException extends AuthenticationException {
    public static final String MESSAGE="Your access has changed, please sign in again";
    public AccessChangedException(){super(MESSAGE);}
}
