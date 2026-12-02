package dev.simi.waybill.tracking;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import tools.jackson.databind.json.JsonMapper;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes scans as persistent messages and waits for the broker's confirm on each, all
 * sent first and then awaited, so a batch costs one round trip of waiting rather than one
 * per scan. A scan the broker couldn't route comes back as a return and counts as failed,
 * like a nack or a timeout.
 */
@Component
class RabbitScanPublisher implements ScanPublisher {

	private final RabbitTemplate rabbit;

	private final JsonMapper json;

	private final long confirmTimeoutMillis;

	RabbitScanPublisher(RabbitTemplate rabbit, JsonMapper json, IngestProperties properties) {
		this.rabbit = rabbit;
		this.json = json;
		this.confirmTimeoutMillis = properties.confirmTimeout().toMillis();
	}

	@Override
	public void publish(List<Scan> scans) {
		List<Message> messages = new ArrayList<>(scans.size());
		for (Scan scan : scans) {
			messages.add(message(ScanMessage.of(scan), ScanMessage.TYPE, scan.sourceEventId()));
		}
		send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.ROUTING_KEY, messages);
	}

	@Override
	public void publishBagScans(List<BagScan> scans) {
		List<Message> messages = new ArrayList<>(scans.size());
		for (BagScan scan : scans) {
			messages.add(message(BagScanMessage.of(scan), BagScanMessage.TYPE, scan.sourceEventId()));
		}
		send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.BAG_ROUTING_KEY, messages);
	}

	@Override
	public void publishClosing(BagClosing closing) {
		send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.BAG_ROUTING_KEY,
				List.of(message(BagClosingMessage.of(closing), BagClosingMessage.TYPE, closing.sourceEventId())));
	}

	private Message message(Object body, String type, UUID sourceEventId) {
		return MessageBuilder.withBody(json.writeValueAsBytes(body))
			.setContentType(MessageProperties.CONTENT_TYPE_JSON)
			.setType(type)
			.setDeliveryMode(MessageDeliveryMode.PERSISTENT)
			.setMessageId(sourceEventId.toString())
			.build();
	}

	/** Sends and waits for every confirm. Also what both consumers park with. */
	void send(String exchange, String routingKey, List<Message> messages) {
		List<CorrelationData> pending = new ArrayList<>(messages.size());
		try {
			for (Message message : messages) {
				CorrelationData correlation = new CorrelationData(UUID.randomUUID().toString());
				rabbit.send(exchange, routingKey, message, correlation);
				pending.add(correlation);
			}
		}
		catch (AmqpException ex) {
			throw new ScanPublishException("broker unavailable", ex);
		}

		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(confirmTimeoutMillis);
		for (CorrelationData correlation : pending) {
			CorrelationData.Confirm confirm;
			try {
				confirm = correlation.getFuture().get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
			}
			catch (TimeoutException ex) {
				throw new ScanPublishException("no confirm within " + confirmTimeoutMillis + " ms", ex);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new ScanPublishException("interrupted waiting for a confirm", ex);
			}
			catch (ExecutionException ex) {
				throw new ScanPublishException("confirm failed", ex.getCause());
			}
			if (!confirm.ack()) {
				throw new ScanPublishException("broker refused a message: " + confirm.reason());
			}
			// The return arrives before the confirm, so it is set by now if there is one.
			ReturnedMessage returned = correlation.getReturned();
			if (returned != null) {
				throw new ScanPublishException(
						"no queue for " + exchange + "/" + routingKey + ": " + returned.getReplyText());
			}
		}
	}

}
