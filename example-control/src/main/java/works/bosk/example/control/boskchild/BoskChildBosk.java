package works.bosk.example.control.boskchild;

import org.springframework.stereotype.Component;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.exceptions.InvalidTypeException;

/**
 * The child service's Bosk. Its state is exposed through the Bosk Spring Boot maintenance API, which
 * supplies path-addressed client-chosen identity, revision-derived ETags, and conditional
 * {@code PUT}/{@code DELETE} evaluated at the store.
 */
@Component
public class BoskChildBosk extends Bosk<BoskChildState> {
	public BoskChildBosk() throws InvalidTypeException {
		super(
			"BoskChild",
			BoskChildState.class,
			_ -> new BoskChildState(Catalog.empty()),
			BoskConfig.simple()
		);
	}
}
