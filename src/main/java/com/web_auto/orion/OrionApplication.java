package com.web_auto.orion;

import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import com.web_auto.orion.service.ExecutionLoopService;

@SpringBootApplication
public class OrionApplication {

	public static void main(String[] args) {
		SpringApplication.run(OrionApplication.class, args);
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
			String goal = "Hey am coming home so i want u to just download the valorant installer exe file from its offical site i wanna playit after i reach";
//			String goal = "search me a flight from delhi to pune in indigo on 7th jan 2027 one way";
//			String goal = "open gemini and ask this 'whats the highest u can answer me in' ";

			//HARD GOALS:-
//			String goal = "Search for Chandigarh, zoom into the city, locate Panjab University and inspect nearby places.";
//			String goal = "Open Google Maps and search for Chandigarh. Locate Panjab University, open its place details, and find nearby restaurants. Identify three restaurants and report their names and ratings. Do not navigate to Street View. Avoid repeating searches or actions that have already succeeded.";
//			String goal = "Search for Chandigarh, open its article, navigate to History and extract three interesting facts.";
//			String goal = "Go to practicesoftwaretesting.com, filter products by the \"Power Tools\" category, sort by Price (High - Low), open the first product, increase the quantity to 2, and add it to the cart.";
//			String goal = "open coffee cart dot app and order me one espresso one cappuccino and an americano then check the cart and if any promo popup shows up just skip it";
//			String goal = "open table convert dot com csv generator and make a small table with four columns product category units sold and price then fill in five rows of sample electronics items with realistic numbers and hit download";
			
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
