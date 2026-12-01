package io.quarkiverse.hivemqclient.deployment;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.DockerImageName;

import io.quarkus.deployment.Feature;
import io.quarkus.deployment.IsNormal;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.annotations.BuildSteps;
import io.quarkus.deployment.builditem.DevServicesResultBuildItem;
import io.quarkus.deployment.builditem.DockerStatusBuildItem;
import io.quarkus.deployment.builditem.LaunchModeBuildItem;
import io.quarkus.deployment.builditem.Startable;
import io.quarkus.deployment.dev.devservices.DevServicesConfig;
import io.quarkus.devservices.common.ContainerLocator;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.configuration.ConfigUtils;

/**
 * Starts a HiveMQ broker as dev service if needed.
 */
@BuildSteps(onlyIfNot = IsNormal.class, onlyIf = DevServicesConfig.Enabled.class)
public class MqttDevServicesProcessor {

    private static final Logger log = Logger.getLogger(MqttDevServicesProcessor.class);

    /**
     * Label to add to shared Dev Service for MQTT running in containers.
     * This allows other applications to discover the running service and use it instead of starting a new instance.
     */
    private static final String DEV_SERVICE_LABEL = "quarkus-dev-service-mqtt";

    private static final int MQTT_PORT = 1883;

    private static final String HIVEMQ_HOST = "mp.messaging.connector.smallrye-mqtt-hivemq.host";
    private static final String HIVEMQ_PORT = "mp.messaging.connector.smallrye-mqtt-hivemq.port";

    private static final ContainerLocator mqttContainerLocator = new ContainerLocator(DEV_SERVICE_LABEL, MQTT_PORT);

    @BuildStep
    public DevServicesResultBuildItem startMqttDevService(
            DockerStatusBuildItem dockerStatusBuildItem,
            LaunchModeBuildItem launchMode,
            DevServicesConfig devServicesConfig) {

        MqttDevServiceCfg config = getConfiguration();
        if (devServiceDisabled(dockerStatusBuildItem, config)) {
            return null;
        }

        return mqttContainerLocator
                .locateContainer(config.serviceName, config.shared, launchMode.getLaunchMode())
                .map(containerAddress -> DevServicesResultBuildItem.discovered()
                        .feature(Feature.MESSAGING_MQTT)
                        .containerId(containerAddress.getId())
                        .config(Map.of(
                                HIVEMQ_HOST, containerAddress.getHost(),
                                HIVEMQ_PORT, String.valueOf(containerAddress.getPort())))
                        .build())
                .orElseGet(() -> DevServicesResultBuildItem.owned()
                        .feature(Feature.MESSAGING_MQTT)
                        .serviceConfig(config)
                        .startable(() -> new ConfiguredMqttContainer(
                                DockerImageName.parse(config.imageName).asCompatibleSubstituteFor("mqtt"),
                                config.fixedExposedPort,
                                launchMode.getLaunchMode() == LaunchMode.DEVELOPMENT ? config.serviceName : null,
                                devServicesConfig.timeout())
                                .withEnv(config.containerEnv))
                        .postStartHook(container -> log.info("Dev Services for MQTT started."))
                        .configProvider(container -> Map.of(
                                HIVEMQ_HOST, container.getHost(),
                                HIVEMQ_PORT, String.valueOf(container.getPort())))
                        .build());
    }

    private boolean devServiceDisabled(DockerStatusBuildItem dockerStatusBuildItem, MqttDevServiceCfg config) {
        if (!config.devServicesEnabled) {
            log.debug("Not starting Dev Services for MQTT, as it has been disabled in the config.");
            return true;
        }

        if (!hasMqttChannelWithoutHostAndPort()) {
            log.debug("Not starting Dev Services for MQTT, all the channels are configured.");
            return true;
        }

        if (!dockerStatusBuildItem.isContainerRuntimeAvailable()) {
            log.warn("Docker isn't working, please configure the MQTT broker location.");
            return true;
        }

        return false;
    }

    private boolean hasMqttChannelWithoutHostAndPort() {
        Config config = ConfigProvider.getConfig();
        boolean isConfigured;
        for (String name : config.getPropertyNames()) {
            boolean isIncoming = name.startsWith("mp.messaging.incoming.");
            boolean isOutgoing = name.startsWith("mp.messaging.outgoing.");
            boolean isConnector = name.endsWith(".connector");
            if ((isIncoming || isOutgoing) && isConnector) {
                String connectorValue = config.getValue(name, String.class);
                boolean isMqtt = connectorValue.equalsIgnoreCase("smallrye-mqtt-hivemq");
                boolean hasHost = ConfigUtils.isPropertyPresent(name.replace(".connector", ".host"));
                boolean hasPort = ConfigUtils.isPropertyPresent(name.replace(".connector", ".port"));
                isConfigured = isMqtt && (hasHost || hasPort);

                if (!isConfigured) {
                    return true;
                }
            }
        }
        return false;
    }

    private MqttDevServiceCfg getConfiguration() {
        Config config = ConfigProvider.getConfig();
        boolean globalDevServiceEnabled = config.getOptionalValue("quarkus.devservices.enabled", Boolean.class).orElse(true);
        boolean mqttDevServiceEnabled = config.getOptionalValue("quarkus.hivemq.devservices.enabled", Boolean.class)
                .orElse(true);

        boolean devServicesEnabled = globalDevServiceEnabled && mqttDevServiceEnabled;
        String imageName = config.getOptionalValue("quarkus.hivemq.devservices.image-name", String.class)
                .orElse("hivemq/hivemq4");
        Integer fixedExposedPort = config.getOptionalValue("quarkus.hivemq.devservices.port", Integer.class).orElse(0);
        boolean shared = config.getOptionalValue("quarkus.hivemq.devservices.shared", Boolean.class).orElse(false);
        String serviceName = config.getOptionalValue("quarkus.hivemq.devservices.service-name", String.class).orElse("mqtt");
        Map<String, String> containerEnv = new HashMap<>();

        return new MqttDevServiceCfg(devServicesEnabled, imageName, fixedExposedPort, shared, serviceName, containerEnv);
    }

    private static final class MqttDevServiceCfg {

        private final boolean devServicesEnabled;
        private final String imageName;
        private final Integer fixedExposedPort;
        private final boolean shared;
        private final String serviceName;
        private final Map<String, String> containerEnv;

        public MqttDevServiceCfg(boolean devServicesEnabled, String imageName, Integer fixedExposedPort,
                boolean shared, String serviceName, Map<String, String> containerEnv) {
            this.devServicesEnabled = devServicesEnabled;
            this.imageName = imageName;
            this.fixedExposedPort = fixedExposedPort;
            this.shared = shared;
            this.serviceName = serviceName;
            this.containerEnv = containerEnv;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            MqttDevServiceCfg that = (MqttDevServiceCfg) o;
            return devServicesEnabled == that.devServicesEnabled && Objects.equals(imageName, that.imageName)
                    && Objects.equals(fixedExposedPort, that.fixedExposedPort)
                    && Objects.equals(containerEnv, that.containerEnv);
        }

        @Override
        public int hashCode() {
            return Objects.hash(devServicesEnabled, imageName, fixedExposedPort, containerEnv);
        }
    }

    /**
     * Container configuring and starting the HiveMQ broker.
     */
    private static final class ConfiguredMqttContainer extends GenericContainer<ConfiguredMqttContainer>
            implements Startable {

        private final int port;

        private ConfiguredMqttContainer(
                DockerImageName dockerImageName,
                int fixedExposedPort,
                String serviceName,
                Optional<Duration> timeout) {
            super(dockerImageName);
            this.port = fixedExposedPort;
            withExposedPorts(MQTT_PORT);
            withNetwork(Network.SHARED);
            if (serviceName != null) { // Only adds the label in dev mode.
                withLabel(DEV_SERVICE_LABEL, serviceName);
            }
            timeout.ifPresent(this::withStartupTimeout);
        }

        @Override
        protected void configure() {
            super.configure();
            if (port > 0) {
                addFixedExposedPort(port, MQTT_PORT);
            }
        }

        @Override
        public String getConnectionInfo() {
            return getHost() + ":" + getPort();
        }

        @Override
        public void close() {
            super.close();
        }

        public int getPort() {
            return getMappedPort(MQTT_PORT);
        }
    }
}
