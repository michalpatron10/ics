package com.ics.gateway;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, ClientRegistrationRepository registrations,
                                                   CorsConfigurationSource corsConfigurationSource) throws Exception {
        RequestCache requestCache = new HttpSessionRequestCache();
        http.authorizeHttpRequests(auth ->
                auth.requestMatchers("/actuator/**").permitAll()
                    .anyRequest().authenticated()
            )
            .oauth2Login(Customizer.withDefaults())
            .oauth2Client(Customizer.withDefaults())
            .requestCache(cache -> cache.requestCache(requestCache))
            .addFilterBefore(new TenantLoginFilter(registrations, requestCache), AuthorizationFilter.class)
            .cors(cors -> cors.configurationSource(corsConfigurationSource));

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource(
        CorsConfiguration config, @Value("${ics.gateway.cors.mapping-path}") String mappingPath) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration(mappingPath, config);
        return source;
    }

    @Bean
    @ConfigurationProperties(prefix = "ics.gateway.cors")
    public CorsConfiguration corsConfiguration() {
        return new CorsConfiguration();
    }
}
