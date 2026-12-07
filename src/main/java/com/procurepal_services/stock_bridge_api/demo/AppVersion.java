package com.procurepal_services.stock_bridge_api.demo;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Component;

/**
 * This build of the app, for "which version filled this demo" (V114; owner, 2026-12-06). It is the build's version and
 * time from {@code META-INF/build-info.properties} (the build-info goal in pom.xml), so every deploy is a new version:
 * the Docker build leaves out .git, so there is no commit to name. "dev" when run without a build (an IDE), where every
 * demo counts as current.
 */
@Component
public class AppVersion {

    private final String current;

    public AppVersion(ObjectProvider<BuildProperties> build) {
        BuildProperties properties = build.getIfAvailable();
        this.current = properties == null || properties.getTime() == null
                ? "dev"
                : properties.getVersion() + " " + properties.getTime();
    }

    public String current() {
        return current;
    }
}
