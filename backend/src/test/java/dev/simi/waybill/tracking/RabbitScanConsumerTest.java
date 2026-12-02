package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.dao.TransientDataAccessResourceException;

import dev.simi.waybill.tracking.ScanIngestion.IngestionResult;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// The database being away, which the container tests can't easily stage: the batch is
// retried in place and only acked once written, never parked.
class RabbitScanConsumerTest {

	private final ScanIngestion ingestion = mock(ScanIngestion.class);

	private final RabbitScanPublisher publisher = mock(RabbitScanPublisher.class);

	private final Channel channel = mock(Channel.class);

	private final JsonMapper json = JsonMapper.builder().build();

	private final RabbitScanConsumer consumer = new RabbitScanConsumer(ingestion, publisher, json,
			new IngestProperties(500, Duration.ofMillis(200), 1000, 2, Duration.ofSeconds(5), Duration.ofSeconds(1), 1),
			new SimpleMeterRegistry());

	@Test
	void aBatchIsRetriedInPlaceWhileTheDatabaseIsAway() throws Exception {
		when(ingestion.ingest(anyList())).thenThrow(new TransientDataAccessResourceException("database away"))
			.thenReturn(new IngestionResult(1, 0, 0, List.of(), Set.of("ZZ100000015RO")));
		Message message = message(7);

		consumer.onBatch(List.of(message), channel);

		verify(ingestion, times(2)).ingest(anyList());
		verify(channel).basicAck(7, false);
		verify(channel, never()).basicNack(7, false, true);
		verify(publisher, never()).send(anyString(), anyString(), anyList());
	}

	@Test
	void shuttingDownMidRetryHandsTheBatchBack() throws Exception {
		when(ingestion.ingest(anyList())).thenThrow(new TransientDataAccessResourceException("database away"));
		Message message = message(9);

		Thread.currentThread().interrupt();
		try {
			consumer.onBatch(List.of(message), channel);
		}
		finally {
			Thread.interrupted();
		}

		verify(channel).basicNack(9, false, true);
		verify(channel, never()).basicAck(9, false);
	}

	private Message message(long deliveryTag) {
		Scan scan = new Scan(EventSource.HANDHELD, UuidV7.now(), S10Number.of("ZZ", "10000001", "RO"), EventType.POSTED,
				Instant.now(), 120, null, Instant.now());
		Message message = MessageBuilder.withBody(json.writeValueAsBytes(ScanMessage.of(scan)))
			.setType(ScanMessage.TYPE)
			.build();
		message.getMessageProperties().setDeliveryTag(deliveryTag);
		return message;
	}

}
