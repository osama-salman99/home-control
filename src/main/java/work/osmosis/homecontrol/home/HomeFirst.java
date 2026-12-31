package work.osmosis.homecontrol.home;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.stereotype.Component;

/**
 * Makes every part of the app wait for the home file ({@link HomeFile}) before it is made. The home is held in one
 * place for all ({@link Home}), and some parts look at it while they are made (where the sensors hang, for one): a
 * part made before the file was read would see no home and say nothing of it. Without this the order was only how
 * the parts happen to be found and who asks for whom.
 */
@Component
class HomeFirst implements BeanFactoryPostProcessor {

    private static final String OURS = "work.osmosis.homecontrol.";

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory factory) {
        List<String> files = List.of(factory.getBeanNamesForType(HomeFile.class, true, false));
        if (files.isEmpty()) {
            return;
        }
        for (String name : factory.getBeanDefinitionNames()) {
            Class<?> type = files.contains(name) ? null : factory.getType(name, false);
            if (type == null || !type.getName().startsWith(OURS) || BeanFactoryPostProcessor.class.isAssignableFrom(type)) {
                continue;
            }
            BeanDefinition part = factory.getBeanDefinition(name);
            Set<String> first = new LinkedHashSet<>(files);
            if (part.getDependsOn() != null) {
                first.addAll(List.of(part.getDependsOn()));
            }
            part.setDependsOn(first.toArray(String[]::new));
        }
    }
}
