package cn.paperly;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = {"cn.paperly.common", "cn.paperly.identity", "cn.paperly.report", "cn.paperly.files", "cn.paperly.jobs", "cn.paperly.notification", "cn.paperly.defense", "cn.paperly.summary", "cn.paperly.assistant"}, exclude = org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
public class PaperlyApplication {
    public static void main(String[] args) {
        SpringApplication.run(PaperlyApplication.class, args);
    }
}
