package com.ruoyi.starhub;

import com.ruoyi.common.utils.SecurityUtils;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import javax.sql.DataSource;
import org.springframework.core.env.Environment;

@Configuration
@Profile("local")
public class DemoAccounts {
    @Bean
    ApplicationRunner initializeLocalAccounts(DataSource dataSource, Environment env) {
        return args -> {
            JdbcTemplate db = new JdbcTemplate(dataSource);
            for (String login : new String[] {"admin", "observer"}) {
                String secret = env.getRequiredProperty("STARHUB_" + login.toUpperCase() + "_INIT");
                db.update("UPDATE sys_user SET password = ? WHERE user_name = ? AND password = '!local-init'",
                    SecurityUtils.encryptPassword(secret), login);
            }
        };
    }
}
