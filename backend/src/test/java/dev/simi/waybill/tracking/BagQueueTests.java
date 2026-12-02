package dev.simi.waybill.tracking;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.simi.waybill.TestcontainersConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static dev.simi.waybill.tracking.EventType.ANNOUNCED_ELECTRONICALLY;
import static dev.simi.waybill.tracking.EventType.ARRIVED_AT_SORTING_CENTRE;
import static dev.simi.waybill.tracking.ScanIngestionTests.scan;

// Closings and bag scans through the real broker. The bag dead queue is shared, so each
// test looks for its own message by id.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class BagQueueTests {

	private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

	private static final Duration WAIT = Duration.ofSeconds(15);

	private static final String FACILITY = "RO-B-SC";

	@Autowired
	private ScanPublisher publisher;

	@Autowired
	private ScanIngestion ingestion;

	@Autowired
	private TrackingRepository lookup;

	@Autowired
	private RabbitTemplate rabbit;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aQueuedClosingAndBagScanReachEveryItem() {
		List<AwbNumber> items = announced(2);
		String bag = newBagCode();

		publisher.publishClosing(closing(bag, items));
		publisher.publishBagScans(List.of(bagScan(bag, NOW.minusSeconds(60), FACILITY)));

		// Whichever the consumer takes first, the scan ends up on both items.
		await().atMost(WAIT).untilAsserted(() -> {
			for (AwbNumber number : items) {
				assertThat(lookup.findByNumber(number).orElseThrow().events())
					.extracting(TrackedItem.TimelineEvent::type)
					.containsExactly(ANNOUNCED_ELECTRONICALLY, ARRIVED_AT_SORTING_CENTRE);
			}
		});
		assertThat(held(bag)).isZero();
	}

	@Test
	void anotherClosingUnderAUsedCodeIsParked() {
		String bag = newBagCode();
		publisher.publishClosing(closing(bag, announced(1)));
		await().atMost(WAIT).until(() -> bagExists(bag));

		BagClosing other = closing(bag, announced(1));
		publisher.publishClosing(other);

		assertThat(parked(other.sourceEventId().toString()))
			.hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("bag-conflict"));
	}

	@Test
	void aBagScanAtAnUnknownFacilityIsParked() {
		BagScan scan = bagScan(newBagCode(), NOW.minusSeconds(60), "RO-NOPE");

		publisher.publishBagScans(List.of(scan));

		assertThat(parked(scan.sourceEventId().toString()))
			.hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("unknown-facility"));
	}

	// Closed 30 years ahead, so its manifest has no partition to go in. Parked whole,
	// the way a bag scan with a chunk the database refuses is.
	@Test
	void aClosingTheDatabaseRefusesIsParkedWhole() {
		Instant farAhead = NOW.plus(Duration.ofDays(365L * 30));
		BagClosing closing = new BagClosing(EventSource.HANDHELD, UuidV7.now(), newBagCode(), farAhead, 120, null,
				farAhead, announced(2));

		publisher.publishClosing(closing);

		assertThat(parked(closing.sourceEventId().toString())).hasValueSatisfying(message -> {
			assertThat(reason(message)).isEqualTo("unwritable");
			assertThat((String) message.getMessageProperties().getHeader(RabbitScanConsumer.DETAIL_HEADER))
				.startsWith("ERROR: no partition");
		});
		assertThat(bagExists(closing.code())).isFalse();
	}

	@Test
	void aBagScanThatWouldAnnounceItemsIsParkedAsMalformed() {
		String id = UuidV7.now().toString();
		String body = """
				{"source": "HANDHELD", "sourceEventId": "%s", "bag": "%s", "type": "POSTED",
				 "occurredAt": "%s", "utcOffsetMinutes": 120, "receivedAt": "%s"}
				""".formatted(id, newBagCode(), NOW, NOW);

		rabbit.send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.BAG_ROUTING_KEY, raw(body, BagScanMessage.TYPE, id));

		assertThat(parked(id)).hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("malformed"));
	}

	@Test
	void aClosingWithABadNumberIsParkedAsMalformed() {
		String id = UuidV7.now().toString();
		String body = """
				{"source": "HANDHELD", "sourceEventId": "%s", "code": "%s", "closedAt": "%s",
				 "utcOffsetMinutes": 120, "receivedAt": "%s", "items": ["PA100000018RO"]}
				""".formatted(id, newBagCode(), NOW, NOW);

		rabbit.send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.BAG_ROUTING_KEY, raw(body, BagClosingMessage.TYPE, id));

		assertThat(parked(id)).hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("malformed"));
	}

	// An item scan routed to the bag queue by mistake.
	@Test
	void aMessageOfAnotherTypeIsParked() {
		String id = UuidV7.now().toString();

		rabbit.send(ScanQueueConfig.EXCHANGE, ScanQueueConfig.BAG_ROUTING_KEY, raw("{}", ScanMessage.TYPE, id));

		assertThat(parked(id)).hasValueSatisfying(message -> assertThat(reason(message)).isEqualTo("malformed"));
	}

	private List<AwbNumber> announced(int count) {
		List<AwbNumber> numbers = Stream.generate(ScanIngestionTests::newNumber).distinct().limit(count).toList();
		ingestion.ingest(numbers.stream()
			.map(number -> scan(number, ANNOUNCED_ELECTRONICALLY, NOW.minusSeconds(7200)))
			.toList());
		return numbers;
	}

	private boolean bagExists(String code) {
		return jdbc.sql("SELECT count(*) FROM tracking.bag WHERE code = :code")
			.param("code", code)
			.query(Integer.class)
			.single() == 1;
	}

	private int held(String code) {
		return jdbc.sql("SELECT count(*) FROM tracking.held_bag_scan WHERE bag_code = :code")
			.param("code", code)
			.query(Integer.class)
			.single();
	}

	// Drains the bag dead queue until this message turns up, like ScanQueueTests does
	// for scans.
	private Optional<Message> parked(String messageId) {
		Message[] found = new Message[1];
		await().atMost(WAIT).until(() -> {
			Message message = rabbit.receive(ScanQueueConfig.BAG_DEAD_QUEUE, 500);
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

	private static Message raw(String body, String type, String id) {
		return MessageBuilder.withBody(body.getBytes(StandardCharsets.UTF_8))
			.setContentType(MessageProperties.CONTENT_TYPE_JSON)
			.setType(type)
			.setMessageId(id)
			.build();
	}

	private static String newBagCode() {
		return "TESTBAG" + ThreadLocalRandom.current().nextLong(1_000_000_000_000L);
	}

	private static BagClosing closing(String code, List<AwbNumber> items) {
		return new BagClosing(EventSource.HANDHELD, UuidV7.now(), code, NOW.minusSeconds(600), 120, FACILITY, NOW,
				items);
	}

	private static BagScan bagScan(String code, Instant occurredAt, String facility) {
		return new BagScan(EventSource.HANDHELD, UuidV7.now(), code, ARRIVED_AT_SORTING_CENTRE, occurredAt, 120,
				facility, NOW);
	}

}
