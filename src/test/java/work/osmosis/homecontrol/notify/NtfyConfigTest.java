package work.osmosis.homecontrol.notify;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

class NtfyConfigTest {

    /**
     * The setting Ntfy reads is where the file puts it (a typo there switched the fallback off without a word), and
     * it comes from the server's own setting: no topic is written into the app.
     */
    @Test
    void theFallbackTopicIsWhereNtfyReadsIt() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties p = yaml.getObject();
        assertThat(p.getProperty("home.alerts.ntfy-url")).isEqualTo("${HOME_ALERTS_NTFY_URL:}");
    }
}
