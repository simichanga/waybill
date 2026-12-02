package dev.simi.waybill.tracking;

import java.util.List;

/**
 * Hands scans to ingestion. The app's own seam in front of the broker, so a later move
 * off RabbitMQ changes one adapter and not its callers (architecture.md, "Queue").
 */
interface ScanPublisher {

	/**
	 * Returns once the broker holds every scan durably.
	 * @throws ScanPublishException if any of them may not have arrived; the caller
	 * retries the lot, and ingestion drops the ones that did
	 */
	void publish(List<Scan> scans);

	/** Like {@link #publish}, onto the bag queue. */
	void publishBagScans(List<BagScan> scans);

	/** Like {@link #publish}: a closing sent again is a duplicate and changes nothing. */
	void publishClosing(BagClosing closing);

	class ScanPublishException extends RuntimeException {

		ScanPublishException(String message) {
			super(message);
		}

		ScanPublishException(String message, Throwable cause) {
			super(message, cause);
		}

	}

}
