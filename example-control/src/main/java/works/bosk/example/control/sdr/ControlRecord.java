package works.bosk.example.control.sdr;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Version;

/**
 * The Spring Data REST child's controllable entity.
 *
 * <p>
 * {@code version} is the store's optimistic-locking version and is what Spring Data REST exposes as
 * the entity tag. {@code revision} is the controller's desired-state stamp, carried in the payload
 * so the controller can decide whether the child is ahead of or behind its setpoint. {@code value}
 * is the controlled state itself.
 */
@Entity
public class ControlRecord {
	@Id
	private String id;

	@Version
	private Long version;

	private String revision;

	@Column(name = "controlled_value")
	private String value;

	protected ControlRecord() {
	}

	public ControlRecord(String id, String revision, String value) {
		this.id = id;
		this.revision = revision;
		this.value = value;
	}

	public String getId() {
		return id;
	}

	public void setId(String id) {
		this.id = id;
	}

	public Long getVersion() {
		return version;
	}

	public void setVersion(Long version) {
		this.version = version;
	}

	public String getRevision() {
		return revision;
	}

	public void setRevision(String revision) {
		this.revision = revision;
	}

	public String getValue() {
		return value;
	}

	public void setValue(String value) {
		this.value = value;
	}
}
