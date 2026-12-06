package dev.simi.waybill.tracking;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import dev.simi.waybill.tracking.RabbitScanConsumer.Reason;

/**
 * Feeds the bag queue into {@link BagIngestion}, one message at a time, parking and
 * retrying as {@link RabbitScanConsumer} does. A bag is parked or retried whole, never
 * item by item: every chunk dedups, so a replay or retry writes only what is missing.
 * Expansion stays in here; the item scans never go back on a queue.
 */
@Component
class RabbitBagConsumer {

	private static final Duration FIRST_RETRY_DELAY = Duration.ofSeconds(1);

	private static final Logger log = LoggerFactory.getLogger(RabbitBagConsumer.class);

	private final BagIngestion bags;

	private final RabbitScanPublisher publisher;

	private final JsonMapper json;

	private final Duration maxRetryDelay;

	private final MeterRegistry meters;

	private final Counter retries;

	RabbitBagConsumer(BagIngestion bags, RabbitScanPublisher publisher, JsonMapper json, IngestProperties properties,
			MeterRegistry meters) {
		this.bags = bags;
		this.publisher = publisher;
		this.json = json;
		this.maxRetryDelay = properties.maxRetryDelay();
		this.meters = meters;
		this.retries = Counter.builder("tracking.ingest.bags.retries")
			.description("Bag messages that failed and will be retried in place")
			.register(meters);
	}

	@RabbitListener(id = "bag-consumer", queues = ScanQueueConfig.BAG_QUEUE, containerFactory = "bagListenerFactory")
	void onMessage(Message message, Channel channel) throws IOException {
		Object read;
		Exception malformed = null;
		try {
			read = read(message);
		}
		catch (IllegalArgumentException | JacksonException ex) {
			read = null;
			malformed = ex;
		}

		Duration delay = FIRST_RETRY_DELAY;
		while (true) {
			try {
				if (malformed != null) {
					park(message, Reason.MALFORMED, malformed);
				}
				else {
					write(message, read);
				}
				break;
			}
			catch (RuntimeException ex) {
				retries.increment();
				log.warn("bag message {} failed, retrying in {}", message.getMessageProperties().getMessageId(), delay,
						ex);
				if (!RabbitScanConsumer.sleep(delay)) {
					// Shutting down: hand it back for another consumer.
					channel.basicNack(message.getMessageProperties().getDeliveryTag(), false, true);
					return;
				}
				Duration doubled = delay.multipliedBy(2);
				delay = doubled.compareTo(maxRetryDelay) > 0 ? maxRetryDelay : doubled;
			}
		}
		channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
	}

	private Object read(Message message) {
		String type = message.getMessageProperties().getType();
		if (BagClosingMessage.TYPE.equals(type)) {
			return json.readValue(message.getBody(), BagClosingMessage.class).toClosing();
		}
		if (BagScanMessage.TYPE.equals(type)) {
			return json.readValue(message.getBody(), BagScanMessage.class).toBagScan();
		}
		throw new IllegalArgumentException("unknown message type " + type);
	}

	/**
	 * Writes it, or parks it when it can never be written as sent. Throws on anything
	 * else, for the caller to retry.
	 */
	private void write(Message message, Object read) {
		Reason reason;
		try {
			reason = ingest(read);
		}
		catch (DataIntegrityViolationException ex) {
			park(message, Reason.UNWRITABLE, ex);
			return;
		}
		if (reason != null) {
			park(message, reason, null);
		}
	}

	private Reason ingest(Object read) {
		if (read instanceof BagClosing closing) {
			return switch (bags.close(closing).outcome()) {
				case CLOSED, DUPLICATE -> null;
				case CONFLICT -> Reason.BAG_CONFLICT;
				case UNKNOWN_FACILITY -> Reason.UNKNOWN_FACILITY;
			};
		}
		return switch (bags.scan((BagScan) read).outcome()) {
			case EXPANDED, HELD -> null;
			case UNKNOWN_FACILITY -> Reason.UNKNOWN_FACILITY;
			case NOT_OWNER -> Reason.NOT_BAG_OWNER;
		};
	}

	// Confirmed before the original is acked, as for scans.
	private void park(Message message, Reason reason, Exception cause) {
		publisher.send(ScanQueueConfig.BAG_DEAD_EXCHANGE, "",
				List.of(RabbitScanConsumer.parkedCopy(message, reason, cause)));
		meters.counter("tracking.ingest.parked", "reason", reason.header).increment();
	}

}
