package works.bosk.example.control.boskchild;

import works.bosk.Catalog;
import works.bosk.StateTreeNode;

public record BoskChildState(Catalog<ControlledChild> children) implements StateTreeNode {
}
