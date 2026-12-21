package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.beans.BeansEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.env.EnvironmentEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.info.InfoEndpointAutoConfiguration;
import org.springframework.boot.actuate.endpoint.web.ExposableWebEndpoint;
import org.springframework.boot.actuate.endpoint.web.WebEndpointsSupplier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

/**
 * Asks Spring itself which actuator endpoints it would serve on the web with this project's real {@code application.yml}, instead of
 * reading the YAML text (Sourcery on the metrics PR: a text check passes if the setting is misspelt or overridden, and the live check
 * only probes a list of URLs). Metrics are served by the guarded route {@code /v1/admin/metrics}; the actuator must add no second door.
 *
 * <p>The control case turns exposure on and expects endpoints to be found, so this test cannot pass by looking at nothing.
 */
class ActuatorExposureTest {

    private WebApplicationContextRunner runner() {
        return new WebApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())   // loads src/main/resources/application.yml
                .withConfiguration(AutoConfigurations.of(EndpointAutoConfiguration.class, WebEndpointAutoConfiguration.class,
                        BeansEndpointAutoConfiguration.class, EnvironmentEndpointAutoConfiguration.class, InfoEndpointAutoConfiguration.class));
    }

    private static List<String> served(org.springframework.context.ApplicationContext context) {
        return context.getBean(WebEndpointsSupplier.class).getEndpoints().stream().map(ExposableWebEndpoint::getEndpointId)
                .map(Object::toString).sorted().toList();
    }

    @Test
    void withTheRealConfigurationNoActuatorEndpointIsServedOnTheWeb() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(served(context)).isEmpty();
        });
    }

    @Test
    void controlCaseTheSameContextDoesFindEndpointsWhenExposureIsSwitchedOn() {
        runner().withPropertyValues("management.endpoints.web.exposure.exclude=", "management.endpoints.web.exposure.include=beans,env,info")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(served(context)).containsExactly("beans", "env", "info");
                });
    }

    @Test
    void anOperatorWhoSetsIncludeStillGetsNothingBecauseExcludeWins() {
        // Spring's rule: exclude beats include. Someone adding "include=*" for a quick look therefore cannot open the actuator by accident.
        runner().withPropertyValues("management.endpoints.web.exposure.include=*").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(served(context)).isEmpty();
        });
    }
}
