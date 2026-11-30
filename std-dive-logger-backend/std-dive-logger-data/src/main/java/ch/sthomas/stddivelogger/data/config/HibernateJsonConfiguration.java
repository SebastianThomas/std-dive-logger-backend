package ch.sthomas.stddivelogger.data.config;

import org.hibernate.cfg.MappingSettings;
import org.hibernate.type.format.jackson.Jackson3JsonFormatMapper;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Pins Hibernate's JSON format mapper (used for {@code jsonb} columns such as {@code
 * t_diver_activity_stats.stats}) to Jackson 3.
 *
 * <p>Left to auto-detection, Hibernate prefers classic Jackson 2 whenever {@code
 * com.fasterxml.jackson.databind} is on the classpath - which it is, transitively via MinIO - and
 * that bare Jackson 2 mapper has no {@code java.time} module, so reading any blob containing an
 * {@code Instant} fails with "Could not deserialize string to java type".
 */
@Configuration(proxyBeanMethods = false)
public class HibernateJsonConfiguration {

    @Bean
    HibernatePropertiesCustomizer jackson3JsonFormatMapper() {
        return properties ->
                properties.put(
                        MappingSettings.JSON_FORMAT_MAPPER, Jackson3JsonFormatMapper.SHORT_NAME);
    }
}
