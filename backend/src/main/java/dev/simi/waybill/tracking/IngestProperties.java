package dev.simi.waybill.tracking;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.tracking.ingest")
record IngestProperties(int batchSize, Duration receiveTimeout, int prefetch, int concurrency, Duration confirmTimeout,
		Duration maxRetryDelay, int bagConcurrency) {

	IngestProperties {
		if (batchSize < 1 || batchSize > ScanIngestion.MAX_BATCH) {
			throw new IllegalArgumentException("batch-size must be 1 to " + ScanIngestion.MAX_BATCH);
		}
		if (bagConcurrency < 1) {
			throw new IllegalArgumentException("bag-concurrency must be at least 1");
		}
	}

}
