package com.example.notionagent.auth;

/** A service rejected the user's refresh token: they must sign in to it again. */
public class ReauthorizationRequired extends RuntimeException {

    private final String serviceName;

    public ReauthorizationRequired(String serviceName) {
        super("Your " + serviceName + " sign-in has expired. Please sign in again.");
        this.serviceName = serviceName;
    }

    public String serviceName() {
        return serviceName;
    }
}
