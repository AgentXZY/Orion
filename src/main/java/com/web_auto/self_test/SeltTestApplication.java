package com.web_auto.self_test;

import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import com.web_auto.self_test.service.ExecutionLoopService;

@SpringBootApplication
public class SeltTestApplication {

	public static void main(String[] args) {
		SpringApplication.run(SeltTestApplication.class, args);
	}
	
	@Bean
	public CommandLineRunner testRunner(ExecutionLoopService executionLoopService) {
		return args -> {
			// Define your target goal task
			String goal = "Open youtube and play jab we met full movie!";
			
			try {
				executionLoopService.runAutomation(goal);
			} catch (Exception e) {
				System.err.println("❌ Automation execution test run failed: " + e.getMessage());
				e.printStackTrace();
			}
		};
	}
}
