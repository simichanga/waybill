package dev.simi.waybill;

import org.springframework.boot.SpringApplication;

public class TestWaybillApplication {

	public static void main(String[] args) {
		SpringApplication.from(WaybillApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
