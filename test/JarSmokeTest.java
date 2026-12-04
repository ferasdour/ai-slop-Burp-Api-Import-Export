import burp.api.montoya.BurpExtension;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ServiceLoader;

/**
 * Verifies that the packaged extension jar exposes a loadable
 * BurpExtension service. This does not initialize the extension; it only
 * checks the service registration and Java version compatibility.
 */
public final class JarSmokeTest
{
    public static void main(String[] args) throws Exception
    {
        Path jar = Path.of(args[0]);
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{jar.toUri().toURL()},
                JarSmokeTest.class.getClassLoader()))
        {
            ServiceLoader<BurpExtension> services = ServiceLoader.load(BurpExtension.class, loader);
            int count = 0;
            for (BurpExtension extension : services)
            {
                count++;
                System.out.println("Loaded service: " + extension.getClass().getName());
                System.out.println("Class version: "
                        + extension.getClass().getResource("SoapUiExporter.class"));
            }
            if (count == 0)
            {
                throw new IllegalStateException("No BurpExtension service found in " + jar);
            }
            System.out.println("OK: " + count + " extension service(s)");
        }
    }
}
