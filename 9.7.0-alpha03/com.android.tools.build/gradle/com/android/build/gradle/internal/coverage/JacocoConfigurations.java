/*
 * Copyright (C) 2014 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.build.gradle.internal.coverage;

import com.android.annotations.NonNull;

import org.gradle.api.NamedDomainObjectProvider;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;

import java.util.Locale;
import java.util.regex.Pattern;

/** Class to keep track of Jacoco-specific configurations. */
public final class JacocoConfigurations {
    public static final String ANT_CONFIGURATION_NAME = "androidJacocoAnt";

    @NonNull
    public static String getAgentRuntimeDependency(@NonNull String jacocoVersion) {
        return "org.jacoco:org.jacoco.agent:" + jacocoVersion + ":runtime";
    }

    /**
     * Create or retrieve configuration that contains jars necessary for offline instrumentation and
     * the Jacoco report task.
     */
    @NonNull
    public static Configuration getJacocoAntTaskConfiguration(
            @NonNull Project project, @NonNull String jacocoVersion) {
        Configuration configuration =
                project.getConfigurations().findByName(ANT_CONFIGURATION_NAME);
        if (configuration != null) {
            return configuration;
        }

        configuration = project.getConfigurations().create(ANT_CONFIGURATION_NAME);

        configuration.setTransitive(true);
        configuration.setCanBeConsumed(false);
        configuration.setDescription("The Jacoco agent to use to get coverage data.");

        project.getDependencies()
                .add(ANT_CONFIGURATION_NAME, "org.jacoco:org.jacoco.ant:" + jacocoVersion);
        return configuration;
    }

    private static final Pattern SIMPLE_DOT_VERSION =
            Pattern.compile("[a-zA-Z0-9]+(\\.[a-zA-Z0-9]+)*");

    /**
     * Encodes a JaCoCo version into a valid, collision-free Gradle identifier suffix. Standard
     * dot-separated versions (e.g. {@code 0.8.16}) map to {@code 0_8_16}; any other version is
     * prefixed with {@code __} and hex-escapes non-alphanumeric characters so distinct versions
     * never collide.
     */
    @NonNull
    public static String sanitizeVersion(@NonNull String jacocoVersion) {
        String trimmed = jacocoVersion.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("JaCoCo version must not be blank.");
        }
        if (SIMPLE_DOT_VERSION.matcher(trimmed).matches()) {
            return trimmed.replace('.', '_');
        }
        StringBuilder sb = new StringBuilder("__");
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            } else {
                sb.append('_').append(Integer.toHexString(c).toLowerCase(Locale.ROOT)).append('_');
            }
        }
        return sb.toString();
    }

    /**
     * Register or retrieve a version-scoped configuration containing jars for a specific JaCoCo
     * version, allowing a project or report consumer to resolve multiple JaCoCo versions without
     * colliding on {@link #ANT_CONFIGURATION_NAME}.
     */
    @NonNull
    public static NamedDomainObjectProvider<Configuration> getJacocoAntTaskConfigurationForVersion(
            @NonNull Project project, @NonNull String jacocoVersion) {
        String trimmedVersion = jacocoVersion.trim();
        String configurationName = ANT_CONFIGURATION_NAME + "_" + sanitizeVersion(trimmedVersion);
        if (project.getConfigurations().getNames().contains(configurationName)) {
            return project.getConfigurations().named(configurationName);
        }

        return project.getConfigurations()
                .register(
                        configurationName,
                        configuration -> {
                            configuration.setTransitive(true);
                            configuration.setCanBeConsumed(false);
                            configuration.setDescription(
                                    "The Jacoco Ant task classpath for version "
                                            + trimmedVersion
                                            + ".");
                            configuration
                                    .getDependencies()
                                    .add(
                                            project.getDependencies()
                                                    .create(
                                                            "org.jacoco:org.jacoco.ant:"
                                                                    + trimmedVersion));
                        });
    }
}
