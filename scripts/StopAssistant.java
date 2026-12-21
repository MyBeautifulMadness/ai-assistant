import com.sun.tools.attach.VirtualMachine;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.management.ObjectName;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/** Request a Spring context shutdown over the local JDK attach channel. No public admin port. */
class StopAssistant {
    public static void main(String[] args) throws Exception {
        var vm = VirtualMachine.attach(args[0]);
        String address;
        try {
            var properties = vm.getSystemProperties();
            if (!Files.isSameFile(Path.of(properties.getProperty("user.dir")), Path.of("."))
                    || !"true".equals(properties.getProperty("assistant.local.server"))) {
                throw new IllegalStateException("Not the local assistant for this project");
            }
            address = vm.startLocalManagementAgent();
        } finally {
            vm.detach();
        }
        try (var connection = JMXConnectorFactory.connect(new JMXServiceURL(address))) {
            connection.getMBeanServerConnection().invoke(
                new ObjectName("org.springframework.boot:type=Admin,name=SpringApplication"),
                "shutdown", new Object[0], new String[0]);
        }
    }
}
