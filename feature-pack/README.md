# Provision Cazador with halOP

Use JDK 21 for WildFly and Cazador. Set `JDK25_HOME` to a JDK 25 installation for the halOP build. The feature pack requires the merged `wildfly-cazador` checkout with the local OpenTelemetry capture hooks.

1. Install WildFly from the `wildfly-cazador` checkout.

   ```sh
   mvn -B -DskipTests compile test-compile package install
   ```

2. From the Cazador directory, install the backend and build the matching halOP and Cazador feature packs.

   ```sh
   mvn -B compile test-compile package install
   (
     cd tmp/hal-foundation
     export JAVA_HOME="$JDK25_HOME"
     mvn -B -N install
     mvn -B -f bom/pom.xml install
     mvn -B -P op,feature-pack \
       -Dversion.org.wildfly=43.0.0.Final-SNAPSHOT \
       -Dversion.org.wildfly.core=35.0.0.Beta5 \
       compile test-compile package install
   )
   mvn -B -f feature-pack/pom.xml compile test-compile package install
   ```

3. Provision a fresh standalone server, add a management user, and start it.

   ```sh
   galleon.sh provision feature-pack/provision.xml --dir=target/cazador-server
   target/cazador-server/bin/add-user.sh
   target/cazador-server/bin/standalone.sh --stability=preview \
     -Dotel.metrics.exporter=none -Dotel.traces.exporter=none -Dotel.logs.exporter=none
   ```

4. Open [halOP](http://localhost:9990/halop/), sign in, and select **Observability**.

The startup properties keep telemetry local for this example. Use the existing OpenTelemetry exporter settings on servers that already send telemetry to a collector. The `local-observability` layer can be installed with either source layer or with both. Micrometer supplies metrics. OpenTelemetry supplies metrics and spans.

The management operation `/subsystem=local-observability:read-telemetry(signal=metrics,limit=5)` can confirm that capture is active. Run it using a management account authorized to read sensitive telemetry.
