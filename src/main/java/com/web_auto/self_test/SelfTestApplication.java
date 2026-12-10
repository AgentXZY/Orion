package com.web_auto.self_test;

import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import com.web_auto.self_test.service.ExecutionLoopService;

@SpringBootApplication
public class SelfTestApplication {

	public static void main(String[] args) {
		SpringApplication.run(SelfTestApplication.class, args);
	}
	
	// Runs a live browser automation on startup. Disabled in tests via aether.runner.enabled=false.
	@Bean
	@ConditionalOnProperty(name = "aether.runner.enabled", havingValue = "true", matchIfMissing = true)
	public CommandLineRunner testRunner(ExecutionLoopService executionLoopService) {
		return args -> {
			// Define your target goal task
//			String goal = "Open youtube and play kal ho na ho song";
//			String goal = "Play the best football scores of cr7 on youtube";
//			String goal = "open amazon and search for think and grow rich book and add it to my cart";
//			String goal = "I am planning to make a springboot project so name the group as vinam.test , choose the kotline project with the spring version 4.0.7 and download the zip file via spring initlizer site after adding the spring web dependency and lombok dependency to it";
//			String goal = "download me the tlauncher minecraft.exe installer from its official website for mac";
//			String goal = "open youtube and search and play jab we met full movie on it!"; 
//			String goal = "Hey am coming home so i want u to just download the valorant installer exe file from its offical site i wanna playit after i reach";
			String goal = "search me a flight from delhi to pune in indigo on 7th jan 2027 one way";
//			String goal = "open gemini and ask this 'whats the highest u can answer me in' ";

			// Optional override: a goal passed as plain program arguments (non "--" args)
			String argGoal = java.util.Arrays.stream(args)
					.filter(a -> !a.startsWith("--"))
					.collect(java.util.stream.Collectors.joining(" ")).trim();
			if (!argGoal.isEmpty())
				goal = argGoal;

			try {
				executionLoopService.runAutomation(goal);
			} catch (Exception e) {
				System.err.println("❌ Automation execution test run failed: " + e.getMessage());
				e.printStackTrace();
			}
		};
	}
}
