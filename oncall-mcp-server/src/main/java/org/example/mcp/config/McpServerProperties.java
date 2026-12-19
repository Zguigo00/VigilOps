package org.example.mcp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
@Component
@ConfigurationProperties(prefix = "mcp")
public class McpServerProperties {

    private LogsProps logs = new LogsProps();
    private PrometheusProps prometheus = new PrometheusProps();
    private ProbeProps probe = new ProbeProps();
    private DbProps db = new DbProps();
    private WebSearchProps websearch = new WebSearchProps();

    @Data
    public static class LogsProps {
        private String mode = "mock"; // mock | file
        private int maxFileBytes = 512 * 1024;
        private Map<String, String> files = new HashMap<>();
    }

    @Data
    public static class PrometheusProps {
        private String mode = "mock"; // mock | prometheus | probe
        private String baseUrl = "http://localhost:9090";
        private int timeoutSeconds = 10;
    }

    @Data
    public static class ProbeProps {
        private List<String> allowedHosts = new ArrayList<>(List.of("localhost", "127.0.0.1"));
        private String defaultTargetUrl = "http://localhost:8080/health";
        private int latencyThresholdMs = 3000;
        private Map<String, String> headers = new HashMap<>();
    }

    @Data
    public static class DbProps {
        private String mode = "mock"; // mock | jdbc
        private String dialect = "postgresql"; // postgresql | mysql
        private String url = "";
        private String username = "";
        private String password = "";
        private int queryTimeoutSeconds = 5;
        private int maxRows = 50;
    }

    @Data
    public static class WebSearchProps {
        private String mode = "hybrid"; // hybrid | live | mock
        private int timeoutMs = 6000;
        private String tavilyApiKey = "";
    }
}
