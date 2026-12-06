package dev.simi.waybill.tracking;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.core.NestedRuntimeException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import dev.simi.waybill.tracking.ScanIngestion.IngestionResult;

/**
 * Feeds batches off the scan queue into {@link ScanIngestion} and acks them once
 * committed (architecture.md, "Ingestion", "Queue").
 * <p>
 * A scan that can never be written as sent is parked on the dead queue with the reason in
 * a header, for someone to fix the cause and shovel it back: retrying it would fail the
 * same way. If the batch fails because of one such scan, the scans are written one by one
 * so the rest still go in. Anything else (the database or broker away) is retried in
 * place with backoff, holding the batch unacked, so an outage doesn't burn through the
 * queue's delivery limit and park everything.
 */
@Component
class RabbitScanConsumer {

	static final String REASON_HEADER = "x-awb-park-reason";

	static final String DETAIL_HEADER = "x-awb-park-detail";

	private static final Duration FIRST_RETRY_DELAY = Duration.ofSeconds(1);

	private static final int MAX_DETAIL_LENGTH = 500;

	private static final Logger log = LoggerFactory.getLogger(RabbitScanConsumer.class);

	private final ScanIngestion ingestion;

	private final RabbitScanPublisher publisher;

	private final JsonMapper json;

	private final Duration maxRetryDelay;

	private final MeterRegistry meters;

	private final DistributionSummary batchSize;

	private final Timer batchTime;

	private final Counter retries;

	RabbitScanConsumer(ScanIngestion ingestion, RabbitScanPublisher publisher, JsonMapper json,
			IngestProperties properties, MeterRegistry meters) {
		this.ingestion = ingestion;
		this.publisher = publisher;
		this.json = json;
		this.maxRetryDelay = properties.maxRetryDelay();
		this.meters = meters;
		this.batchSize = DistributionSummary.builder("tracking.ingest.batch.size")
			.description("Scans per batch taken off the queue")
			.register(meters);
		this.batchTime = Timer.builder("tracking.ingest.batch")
			.description("Time to write and ack a batch, retries included")
			.register(meters);
		// Rising steadily means a consumer stuck on a batch: the database away, or a
		// failure nobody classified as the scan's own.
		this.retries = Counter.builder("tracking.ingest.batch.retries")
			.description("Batch attempts that failed and will be retried in place")
			.register(meters);
	}

	@RabbitListener(id = "scan-consumer", queues = ScanQueueConfig.QUEUE, containerFactory = "scanListenerFactory")
	void onBatch(List<Message> messages, Channel channel) throws IOException {
		batchSize.record(messages.size());
		Timer.Sample sample = Timer.start(meters);
		List<Delivery> deliveries = new ArrayList<>(messages.size());
		List<Parked> parked = new ArrayList<>();
		for (Message message : messages) {
			try {
				deliveries.add(new Delivery(message, read(message)));
			}
			catch (IllegalArgumentException | JacksonException ex) {
				parked.add(new Parked(message, Reason.MALFORMED, ex));
			}
		}

		Duration delay = FIRST_RETRY_DELAY;
		while (true) {
			try {
				List<Parked> all = new ArrayList<>(parked);
				all.addAll(write(deliveries));
				park(all);
				break;
			}
			catch (RuntimeException ex) {
				retries.increment();
				log.warn("scan batch of {} failed, retrying in {}", messages.size(), delay, ex);
				if (!sleep(delay)) {
					// Shutting down: hand the batch back for another consumer.
					for (Message message : messages) {
						channel.basicNack(message.getMessageProperties().getDeliveryTag(), false, true);
					}
					return;
				}
				Duration doubled = delay.multipliedBy(2);
				delay = doubled.compareTo(maxRetryDelay) > 0 ? maxRetryDelay : doubled;
			}
		}

		for (Message message : messages) {
			channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
		}
		sample.stop(batchTime);
	}

	private Scan read(Message message) {
		if (!ScanMessage.TYPE.equals(message.getMessageProperties().getType())) {
			throw new IllegalArgumentException("unknown message type " + message.getMessageProperties().getType());
		}
		return json.readValue(message.getBody(), ScanMessage.class).toScan();
	}

	/**
	 * Writes the scans and returns those to park. Throws on a failure that isn't any one
	 * scan's fault, for the caller to retry the whole batch.
	 */
	private List<Parked> write(List<Delivery> deliveries) {
		if (deliveries.isEmpty()) {
			return List.of();
		}
		Map<Scan, Message> messageOf = new IdentityHashMap<>();
		deliveries.forEach(delivery -> messageOf.put(delivery.scan(), delivery.message()));
		try {
			return rejected(ingestion.ingest(deliveries.stream().map(Delivery::scan).toList()), messageOf);
		}
		catch (DataIntegrityViolationException ex) {
			// Most likely one scan the database refuses, such as a month with no
			// partition. One at a time finds it; the rolled back batch left nothing.
			log.warn("scan batch refused by the database, writing its {} scans one by one", deliveries.size(), ex);
		}
		List<Parked> parked = new ArrayList<>();
		for (Delivery delivery : deliveries) {
			try {
				parked.addAll(rejected(ingestion.ingest(List.of(delivery.scan())), messageOf));
			}
			catch (DataIntegrityViolationException ex) {
				parked.add(new Parked(delivery.message(), Reason.UNWRITABLE, ex));
			}
		}
		return parked;
	}

	private static List<Parked> rejected(IngestionResult result, Map<Scan, Message> messageOf) {
		return result.rejected()
			.stream()
			.map(scan -> new Parked(messageOf.get(scan), Reason.UNKNOWN_FACILITY, null))
			.toList();
	}

	private void park(List<Parked> parked) {
		if (parked.isEmpty()) {
			return;
		}
		List<Message> dead = new ArrayList<>(parked.size());
		for (Parked entry : parked) {
			dead.add(parkedCopy(entry.message(), entry.reason(), entry.cause()));
		}
		// Confirmed before the originals are acked, so a parked scan is never in neither
		// queue. A crash in between leaves it in both, and replaying it is a no-op.
		publisher.send(ScanQueueConfig.DEAD_EXCHANGE, "", dead);
		for (Parked entry : parked) {
			meters.counter("tracking.ingest.parked", "reason", entry.reason().header).increment();
		}
	}

	/** The message as it goes to a dead queue, with why. Also the bag consumer's. */
	static Message parkedCopy(Message message, Reason reason, Exception cause) {
		String detail = detail(reason, cause);
		if (detail.length() > MAX_DETAIL_LENGTH) {
			detail = detail.substring(0, MAX_DETAIL_LENGTH);
		}
		log.warn("parking {} {}: {}", message.getMessageProperties().getType(),
				message.getMessageProperties().getMessageId(), detail);
		return MessageBuilder.fromClonedMessage(message)
			.setHeader(REASON_HEADER, reason.header)
			.setHeader(DETAIL_HEADER, detail)
			.setHeader("x-awb-parked-at", Instant.now().toString())
			.build();
	}

	// The database's own words: a data access exception's message starts with the
	// whole statement, which would push the error past the length cut.
	private static String detail(Reason reason, Exception exception) {
		Throwable cause = exception;
		if (cause == null) {
			return reason.detail;
		}
		if (cause instanceof NestedRuntimeException nested) {
			cause = nested.getMostSpecificCause();
		}
		return String.valueOf(cause.getMessage());
	}

	static boolean sleep(Duration delay) {
		try {
			Thread.sleep(delay);
			return true;
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private record Delivery(Message message, Scan scan) {
	}

	private record Parked(Message message, Reason reason, Exception cause) {
	}

	/** Why a scan or bag was parked, sent in {@link #REASON_HEADER}. */
	enum Reason {

		MALFORMED("malformed", "not a scan this version can read"),

		UNKNOWN_FACILITY("unknown-facility", "no facility with this code"),

		UNWRITABLE("unwritable", "refused by the database"),

		BAG_CONFLICT("bag-conflict", "another closing already used this bag code"),

		NOT_BAG_OWNER("not-bag-owner", "the bag was closed by another client");

		final String header;

		final String detail;

		Reason(String header, String detail) {
			this.header = header;
			this.detail = detail;
		}

	}

}
