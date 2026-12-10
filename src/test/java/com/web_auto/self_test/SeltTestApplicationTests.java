package com.web_auto.self_test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "aether.runner.enabled=false")
class SeltTestApplicationTests {

	@Test
	void contextLoads() {
	}

}
