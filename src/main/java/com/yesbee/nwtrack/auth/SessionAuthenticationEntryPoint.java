package com.yesbee.nwtrack.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

@Component
public class SessionAuthenticationEntryPoint implements AuthenticationEntryPoint {
    private final ObjectMapper json;
    public SessionAuthenticationEntryPoint(ObjectMapper json){this.json=json;}
    @Override public void commence(HttpServletRequest request,HttpServletResponse response,AuthenticationException exception)throws IOException{
        boolean disabled=false,accessChanged=false;
        for(Throwable cause=exception;cause!=null;cause=cause.getCause()){
            if(cause instanceof JwtValidationException invalid){
                if(invalid.getErrors().stream().anyMatch(e->e.getErrorCode().equals("ACCOUNT_DEACTIVATED")))disabled=true;
                if(invalid.getErrors().stream().anyMatch(e->e.getErrorCode().equals("ACCESS_CHANGED")))accessChanged=true;
            }
        }
        response.setStatus(401);response.setContentType("application/problem+json");response.setHeader("WWW-Authenticate","Bearer error=\"invalid_token\"");
        json.writeValue(response.getOutputStream(),Map.of("type","about:blank","title","Authentication failed","status",401,
            "code",disabled?"ACCOUNT_DEACTIVATED":accessChanged?"ACCESS_CHANGED":"AUTHENTICATION_FAILED","detail",disabled?"Your account has been deactivated":accessChanged?AccessChangedException.MESSAGE:"Session is no longer valid; sign in again.","instance",request.getRequestURI()));
    }
}
