package works.bosk.example.control.boskchild;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * A minimal Bosk-based child service whose controllable nodes live under {@code /children} and are
 * exposed through the maintenance API.
 */
@SpringBootApplication
public class BoskChildApplication {
	public static void main(String[] args) {
		SpringApplication.run(BoskChildApplication.class, args);
	}
}
