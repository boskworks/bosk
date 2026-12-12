package works.bosk.drivers.mongo.internal;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.parallel.ResourceLock;

import static org.junit.jupiter.api.parallel.ResourceAccessMode.READ_WRITE;

/**
 * Indicates that a test uses {@link MultiNodeMongoService} and may change the
 * replica set's state, such as by stepping down the primary.
 * <p>
 * Test classes run in parallel, and an election affects every client of the
 * deployment, so only one such test runs at a time.
 */
@Target({ ElementType.ANNOTATION_TYPE, ElementType.METHOD, ElementType.TYPE })
@Retention(RetentionPolicy.RUNTIME)
@ResourceLock(value = "multiNodeMongo", mode = READ_WRITE)
@interface MultiNodeMongo {
}
