package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

/** A restart must not cut off a request that would have been answered: three settings in two files have to agree. */
class ShutdownSettingsTest {

    private static long number(String manifest, String regex) {
        Matcher m = Pattern.compile(regex).matcher(manifest);
        assertThat(m.find()).as(regex + " is in k8s/app.yaml").isTrue();
        return Long.parseLong(m.group(1));
    }

    @Test
    void thePodOutlivesTheShutdownPhaseWhichOutlivesTheLongestRequest() throws IOException {
        YamlPropertiesFactoryBean f = new YamlPropertiesFactoryBean();
        f.setResources(new ClassPathResource("application.yml"));
        Properties p = f.getObject();
        String manifest = Files.readString(Path.of("k8s/app.yaml"));

        long deadline = Long.parseLong(p.getProperty("app.timeouts.request-deadline-seconds"));
        long phase = Long.parseLong(p.getProperty("spring.lifecycle.timeout-per-shutdown-phase").replace("s", ""));
        long grace = number(manifest, "terminationGracePeriodSeconds: (\\d+)");
        long preStop = number(manifest, "sleep: \\{ seconds: (\\d+) \\}");

        assertThat(p.getProperty("server.shutdown")).isEqualTo("graceful");
        assertThat(phase).as("in-flight requests get at least the request deadline").isGreaterThan(deadline);
        assertThat(grace).as("Kubernetes does not kill the pod before the app has finished").isGreaterThan(preStop + phase);
    }
}
