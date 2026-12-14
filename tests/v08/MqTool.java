// V0.8 acceptance helper (fault injection only, run by tests/v08/recovery-check.mjs through infra/test-v08.ps1).
// Simulates claim messages that are delayed outside RabbitMQ while an administrator rebuilds a campaign:
//   take <vhost> <file>  moves every message of starhub.marketing.claims of the TEST vhost into <file>
//                        (one base64 body per line; messages are acknowledged only after the file is written)
//   put  <vhost> <file>  publishes them again exactly as the relay does (exchange starhub.events, routing key
//                        and type ClaimAccepted, persistent, publisher confirms)
// Refuses any vhost that is not an acceptance vhost (shv08<hex16>), so it can never touch the demo broker data.
// Usage: java -cp <amqp-client.jar;slf4j-api.jar> tests/v08/MqTool.java take|put <vhost> <file>
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ConnectionFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public class MqTool {
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[1].matches("shv08[a-f0-9]{16}")) throw new IllegalArgumentException("usage: take|put <shv08 vhost> <file>");
        var factory = new ConnectionFactory();
        factory.setHost("127.0.0.1");
        factory.setPort(5673);
        factory.setUsername("guest");
        factory.setPassword("guest");
        factory.setVirtualHost(args[1]);
        Path file = Path.of(args[2]);
        try (var connection = factory.newConnection("v08-acceptance-mqtool"); var channel = connection.createChannel()) {
            if ("take".equals(args[0])) {
                List<String> bodies = new ArrayList<>();
                List<Long> tags = new ArrayList<>();
                for (var m = channel.basicGet("starhub.marketing.claims", false); m != null; m = channel.basicGet("starhub.marketing.claims", false)) {
                    bodies.add(Base64.getEncoder().encodeToString(m.getBody()));
                    tags.add(m.getEnvelope().getDeliveryTag());
                }
                Files.write(file, bodies, StandardCharsets.US_ASCII);
                if (!tags.isEmpty()) channel.basicAck(tags.get(tags.size() - 1), true);
                System.out.println("taken " + bodies.size());
            } else if ("put".equals(args[0])) {
                channel.confirmSelect();
                int n = 0;
                for (String line : Files.readAllLines(file, StandardCharsets.US_ASCII)) {
                    if (line.isBlank()) continue;
                    byte[] body = Base64.getDecoder().decode(line.trim());
                    var props = new AMQP.BasicProperties.Builder().type("ClaimAccepted").contentType("application/json")
                            .deliveryMode(2).messageId("late-" + n).build();
                    channel.basicPublish("starhub.events", "ClaimAccepted", true, props, body);
                    n++;
                }
                channel.waitForConfirmsOrDie(5000);
                System.out.println("published " + n);
            } else throw new IllegalArgumentException("take or put");
        }
    }
}
