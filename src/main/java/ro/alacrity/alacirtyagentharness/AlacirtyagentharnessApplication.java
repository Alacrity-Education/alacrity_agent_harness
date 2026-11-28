package ro.alacrity.alacirtyagentharness;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class AlacirtyagentharnessApplication {

	public static void main(String[] args) {
		SpringApplication.run(AlacirtyagentharnessApplication.class, args);
	}

}
