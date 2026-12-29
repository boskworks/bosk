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
 *
 * <p>
 * The Bosk Spring Boot auto-configuration is on the classpath for the Bosk child service in this
 * module, so this application excludes it rather than defining a Bosk of its own.
 */
@SpringBootApplication(excludeName = {
	"works.bosk.spring.boot.BoskAutoConfiguration",
	"works.bosk.spring.boot.BoskMaintenanceAutoConfiguration"
})
public class SdrChildApplication {
	public static void main(String[] args) {
		SpringApplication.run(SdrChildApplication.class, args);
	}
}
