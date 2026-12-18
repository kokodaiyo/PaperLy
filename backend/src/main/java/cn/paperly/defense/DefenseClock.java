package cn.paperly.defense;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
class DefenseClock {
    @Bean
    Clock systemDefenseClock() { return Clock.systemUTC(); }
}
