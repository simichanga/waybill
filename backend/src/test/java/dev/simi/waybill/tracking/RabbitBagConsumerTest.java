package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.dao.TransientDataAccessResourceException;

import dev.simi.waybill.tracking.BagIngestion.ClosingOutcome;
import dev.simi.waybill.tracking.BagIngestion.ClosingResult;
import dev.simi.waybill.tracking.BagIngestion.Expansion;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// The database being away, as in RabbitScanConsumerTest: the bag is retried in place
// and acked once written, never parked.
class RabbitBagConsumerTest {

	private final BagIngestion bags = mock(BagIngestion.class);

	private final RabbitScanPublisher publisher = mock(RabbitScanPublisher.class);

	private final Channel channel = mock(Channel.class);

	private final JsonMapper json = JsonMapper.builder().build();

	private final RabbitBagConsumer consumer = new RabbitBagConsumer(bags, publisher, json,
			new IngestProperties(500, Duration.ofMillis(200), 1000, 2, Duration.ofSeconds(5), Duration.ofSeconds(1), 1),
			new SimpleMeterRegistry());

	@Test
	void aClosingIsRetriedInPlaceWhileTheDatabaseIsAway() throws Exception {
		when(bags.close(any())).thenThrow(new TransientDataAccessResourceException("database away"))
			.thenReturn(new ClosingResult(ClosingOutcome.CLOSED, Expansion.NONE));

		consumer.onMessage(closing(7), channel);

		verify(bags, times(2)).close(any());
		verify(channel).basicAck(7, false);
		verify(channel, never()).basicNack(7, false, true);
		verify(publisher, never()).send(anyString(), anyString(), anyList());
	}

	@Test
	void shuttingDownMidRetryHandsTheClosingBack() throws Exception {
		when(bags.close(any())).thenThrow(new TransientDataAccessResourceException("database away"));

		Thread.currentThread().interrupt();
		try {
			consumer.onMessage(closing(9), channel);
		}
		finally {
			Thread.interrupted();
		}

		verify(channel).basicNack(9, false, true);
		verify(channel, never()).basicAck(9, false);
	}

	private Message closing(long deliveryTag) {
		BagClosing closing = new BagClosing(EventSource.HANDHELD, UuidV7.now(), "TESTBAG1", Instant.now(), 120, null,
				Instant.now(), List.of(S10Number.of("ZZ", "10000001", "RO")));
		Message message = MessageBuilder.withBody(json.writeValueAsBytes(BagClosingMessage.of(closing)))
			.setType(BagClosingMessage.TYPE)
			.build();
		message.getMessageProperties().setDeliveryTag(deliveryTag);
		return message;
	}

}
