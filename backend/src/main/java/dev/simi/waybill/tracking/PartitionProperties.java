package dev.simi.waybill.tracking;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.tracking.partitions")
record PartitionProperties(int monthsAhead) {
}
