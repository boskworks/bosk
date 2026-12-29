package works.bosk.example.control.sdr;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * A small child service whose controllable state is exposed with Spring Data REST.
 *
 * <p>
 * Run with {@code ./gradlew :example-control:bootRun}; the repository is served under
 * {@code /controlRecords}. Each record is a flat entity with a JPA {@code @Version}, so Spring Data
 * REST supplies a strong entity tag for conditional GET and conditional PUT/DELETE.
 */
@SpringBootApplication
public class SdrChildApplication {
	public static void main(String[] args) {
		SpringApplication.run(SdrChildApplication.class, args);
	}
}
