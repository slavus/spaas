package net.slavus.spaas;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

@SpringBootApplication
@EnableFeignClients
public class SpaasApplication {

	public static void main(String[] args) {
		SpringApplication.run(SpaasApplication.class, args);
	}

}
