package dev.simi.waybill.error;

import java.util.List;

/**
 * A request that passed bean validation but is still wrong, for checks that need the
 * domain or the database. Answered like a failed {@code @Valid}: a 400 with the
 * {@code errors} list.
 */
public class InvalidRequestException extends RuntimeException {

	private final List<FieldProblem> errors;

	public InvalidRequestException(List<FieldProblem> errors) {
		super(errors.size() + " invalid field(s)");
		this.errors = List.copyOf(errors);
	}

	public List<FieldProblem> errors() {
		return errors;
	}

	/** {@code field} is the path in the request body, e.g. {@code events[2].number}. */
	public record FieldProblem(String field, String message) {
	}

}
