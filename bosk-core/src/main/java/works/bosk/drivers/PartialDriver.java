package works.bosk.drivers;

import java.io.IOException;
import works.bosk.BoskDriver;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.StateTreeNode;
import works.bosk.exceptions.InvalidTypeException;

/**
 * A driver whose methods all throw {@link UnsupportedOperationException}.
 * <p>
 * Useful as a superclass for a driver that implements only some operations:
 * subclasses override the supported methods, and any unexpected call to another
 * method fails immediately instead of doing something unintended.
 */
public abstract class PartialDriver implements BoskDriver {

	@Override
	public <R extends StateTreeNode> R initialState() throws InvalidTypeException, IOException, InterruptedException {
		throw unsupported("initialState");
	}

	@Override
	public <T> void submitReplacement(Reference<T> target, T newValue) {
		throw unsupported("submitReplacement");
	}

	@Override
	public <T> void submitConditionalReplacement(Reference<T> target, T newValue, Reference<Identifier> precondition, Identifier requiredValue) {
		throw unsupported("submitConditionalReplacement");
	}

	@Override
	public <T> void submitConditionalCreation(Reference<T> target, T newValue) {
		throw unsupported("submitConditionalCreation");
	}

	@Override
	public <T> void submitDeletion(Reference<T> target) {
		throw unsupported("submitDeletion");
	}

	@Override
	public <T> void submitConditionalDeletion(Reference<T> target, Reference<Identifier> precondition, Identifier requiredValue) {
		throw unsupported("submitConditionalDeletion");
	}

	@Override
	public void flush() throws IOException, InterruptedException {
		throw unsupported("flush");
	}

	private UnsupportedOperationException unsupported(String operation) {
		return new UnsupportedOperationException(operation + " is not supported");
	}
}
