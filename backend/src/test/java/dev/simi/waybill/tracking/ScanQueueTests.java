package dev.simi.waybill.tracking;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import dev.simi.waybill.TestcontainersConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static dev.simi.waybill.tracking.EventType.ARRIVED_AT_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.POSTED;
import static dev.simi.waybill.tracking.ScanIngestionTests.newNumber;

// Through the real broker: publish with confirms, the batch consumer, parking. All tests
// share one dead queue, so each looks for its own scans by message id.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ScanQueueTests {

	private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

	private static final Duration WAIT = Duration.ofSeconds(15);

	@Autowired
	private ScanPublisher publisher;

	@Autowired
	private TrackingRepository lookup;

	@Autowired
	private RabbitTemplate rabbit;

	@Autowired
	private RabbitMQContainer broker;

	@Test
	void publishedScansAreIngested() {
		AwbNumber number = newNumber();

		publisher.publish(List.of(scan(number, POSTED, NOW.minusSeconds(60), null),
				scan(number, ARRIVED_AT_SORTING_CENTRE, NOW, "RO-B-SC")));

		await().atMost(WAIT)
			.untilAsserted(() -> assertThat(lookup.findByNumber(number))
				.hasValueSatisfying(item -> assertThat(item.events()).hasSize(2)));
	}

	@Test
	void aScanPublishedTwiceIsWrittenOnce() {
		AwbNumber number = newNumber();
		Scan posted = scan(number, POSTED, NOW, null);

		publisher.publish(List.of(posted));
		publisher.publish(List.of(posted));
		Scan marker = scan(number, ARRIVED_AT_SORTING_CENTRE, NOW.plusSeconds(1), null);
		publisher.publish(List.of(marker));

		// The marker comes after both copies, so once it is in, both copies were seen.
		await().atMost(WAIT)
			.untilAsserted(() -> assertThat(lookup.findByNumber(number))
				.hasValueSatisfying(item -> assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type)
					.containsExactly(POSTED, ARRIVED_AT_SORTING_CENTRE)));
	}

	@Test
	void anUnknownFacilityIsParkedAndTheRestWritten() {
		AwbNumber number = newNumber();
		Scan bad = scan(number, ARRIVED_AT_SORTING_CENTRE, NOW, "NO-SUCH-PLACE");

		publisher.publish(List.of(scan(number, POSTED, NOW.minusSeconds(60), null), bad));

		assertThat(parked(bad))
			.hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("unknown-facility"));
		await().atMost(WAIT)
			.untilAsserted(() -> assertThat(lookup.findByNumber(number))
				.hasValueSatisfying(item -> assertThat(item.events()).hasSize(1)));
	}

	@Test
	void aScanTheDatabaseRefusesIsParkedAndTheRestWritten() {
		// No partition 30 years ahead, so this one fails inside the batch and the
		// consumer has to fall back to one scan at a time.
		AwbNumber good = newNumber();
		Instant farAhead = NOW.plus(Duration.ofDays(365L * 30));
		Scan unwritable = new Scan(EventSource.INTEGRATOR, UuidV7.now(), newNumber(), POSTED, farAhead, 120, null,
				farAhead);

		publisher.publish(List.of(scan(good, POSTED, NOW, null), unwritable));

		assertThat(parked(unwritable)).hasValueSatisfying(message -> {
			assertThat(reason(message)).isEqualTo("unwritable");
			assertThat((String) message.getMessageProperties().getHeader(RabbitScanConsumer.DETAIL_HEADER))
				.startsWith("ERROR: no partition");
		});
		// The two may have gone into different batches, so the good one can still be on
		// its way.
		await().atMost(WAIT).untilAsserted(() -> assertThat(lookup.findByNumber(good)).isPresent());
	}

	@Test
	void aMalformedMessageIsParked() {
		Message garbage = MessageBuilder.withBody("{\"number\": 42".getBytes(StandardCharsets.UTF_8))
			.setContentType(MessageProperties.CONTENT_TYPE_JSON)
			.setType(ScanMessage.TYPE)
			.setMessageId(UuidV7.now().toString())
			.build();

		rabbit.send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.ROUTING_KEY, garbage);

		assertThat(parked(garbage.getMessageProperties().getMessageId()))
			.hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("malformed"));
	}

	@Test
	void aScanWithoutItsUtcOffsetIsParked() {
		String body = """
				{"source": "HANDHELD", "sourceEventId": "%s", "number": "%s", "type": "POSTED",
				 "occurredAt": "%s", "receivedAt": "%s"}
				""".formatted(UuidV7.now(), newNumber().code(), NOW, NOW);
		Message noOffset = MessageBuilder.withBody(body.getBytes(StandardCharsets.UTF_8))
			.setType(ScanMessage.TYPE)
			.setMessageId(UuidV7.now().toString())
			.build();

		rabbit.send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.ROUTING_KEY, noOffset);

		assertThat(parked(noOffset.getMessageProperties().getMessageId()))
			.hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("malformed"));
	}

	@Test
	void aMessageOfAnUnknownTypeIsParked() {
		Message future = MessageBuilder.withBody("{}".getBytes(StandardCharsets.UTF_8))
			.setType("tracking.scan.v99")
			.setMessageId(UuidV7.now().toString())
			.build();

		rabbit.send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.ROUTING_KEY, future);

		assertThat(parked(future.getMessageProperties().getMessageId()))
			.hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("malformed"));
	}

	@Test
	void theQueuesAreQuorumQueuesAndDeadLetterAtLeastOnce() throws Exception {
		String queues = broker
			.execInContainer("rabbitmqctl", "list_queues", "-q", "--formatter", "json", "name", "type", "arguments")
			.getStdout();

		assertThat(queues).contains("\"name\":\"" + ScanQueueConfig.QUEUE + "\"")
			.contains("\"name\":\"" + ScanQueueConfig.DEAD_QUEUE + "\"")
			.contains("\"name\":\"" + ScanQueueConfig.BAG_QUEUE + "\"")
			.contains("\"name\":\"" + ScanQueueConfig.BAG_DEAD_QUEUE + "\"")
			.doesNotContain("\"type\":\"classic\"")
			.contains("x-dead-letter-strategy", "at-least-once", "x-delivery-limit");
	}

	private Optional<Message> parked(Scan scan) {
		return parked(scan.sourceEventId().toString());
	}

	// Drains the dead queue until this message turns up. Others' messages are dropped,
	// which is fine: each test only looks for its own.
	private Optional<Message> parked(String messageId) {
		Message[] found = new Message[1];
		await().atMost(WAIT).until(() -> {
			Message message = rabbit.receive(ScanQueueConfig.DEAD_QUEUE, 500);
			if (message != null && messageId.equals(message.getMessageProperties().getMessageId())) {
				found[0] = message;
			}
			return found[0] != null;
		});
		return Optional.ofNullable(found[0]);
	}

	private static String reason(Message message) {
		return message.getMessageProperties().getHeader(RabbitScanConsumer.REASON_HEADER);
	}

	private static Scan scan(AwbNumber number, EventType type, Instant occurredAt, String facility) {
		return new Scan(EventSource.HANDHELD, UuidV7.now(), number, type, occurredAt, 120, facility, NOW);
	}

}
