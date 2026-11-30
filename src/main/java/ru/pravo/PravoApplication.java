package ru.pravo;

import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import ru.pravo.config.LocalCommands;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class PravoApplication {
    public static void main(String[] args) {
        var app = new SpringApplication(PravoApplication.class);
        if (LocalCommands.requested(args)) {
            app.setWebApplicationType(WebApplicationType.NONE);
            app.run(args).close();
        } else {
            app.run(args);
        }
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
