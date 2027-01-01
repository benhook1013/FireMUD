package net.firedevops.firemud.worldmanagement.tenant;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The install tool's signer of the INITIAL Account barrier observation, on the same socket, trust
 * file and wire format. The real one first looks at the cluster; this one signs what it is asked.
 */
final class FirstWalkInitialAccountSigner implements AutoCloseable {
  private static final String SCHEMA = "firemud-playable-dev-initial-account-barrier-observation-";
  private static final String KEY_ID = "playable_dev_initial_account";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final Path socket;
  private final KeyPair key;
  private final ServerSocketChannel server;
  private final Thread thread;

  FirstWalkInitialAccountSigner(Path directory) throws Exception {
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(3072);
    key = generator.generateKeyPair();
    var trust = JsonNodeFactory.instance.objectNode();
    trust.put("schema", SCHEMA + "trust/v1");
    trust.put("attestorKeyId", KEY_ID);
    trust.put("attestorPublicKeySpkiBase64", base64(key.getPublic().getEncoded()));
    byte[] manifest = OrdinaryFirstWalkCluster.canonical(trust);
    immutable(directory.resolve("trust.json"), manifest);
    immutable(
        directory.resolve("expected-digest"),
        ("sha256:" + OrdinaryFirstWalkCluster.sha256(manifest) + "\n")
            .getBytes(StandardCharsets.US_ASCII));
    socket = directory.resolve("coordination.sock");
    server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
    server.bind(UnixDomainSocketAddress.of(socket));
    thread = Thread.ofPlatform().daemon().name("first-walk-initial-signer").start(this::serve);
  }

  private void serve() {
    while (server.isOpen()) {
      try (var channel = server.accept()) {
        answer(channel);
      } catch (IOException | GeneralSecurityException | RuntimeException refused) {
        // Closing without an answer is the signer's refusal; Game Session reports it.
      }
    }
  }

  private void answer(SocketChannel channel) throws IOException, GeneralSecurityException {
    var line = new ByteArrayOutputStream();
    var input = Channels.newInputStream(channel);
    for (int value = input.read(); value != '\n'; value = input.read()) {
      if (value < 0) return;
      line.write(value);
    }
    var payload = (ObjectNode) JSON.readTree(line.toByteArray());
    payload.put("schema", "firemud.gs.protected-initial-account-barrier-read/v1");
    payload.put("attestorKeyId", KEY_ID);
    payload.put("observationObservedAtEpochMillis", System.currentTimeMillis());
    byte[] signed = OrdinaryFirstWalkCluster.canonical(payload);
    var signature = Signature.getInstance("SHA256withRSA");
    signature.initSign(key.getPrivate());
    signature.update(signed);
    var response = JsonNodeFactory.instance.objectNode();
    response.put("schema", SCHEMA + "response/v1");
    response.put("keyId", KEY_ID);
    response.put("payloadBase64", base64(signed));
    response.put("signatureBase64", base64(signature.sign()));
    var output = new ByteArrayOutputStream();
    output.write(OrdinaryFirstWalkCluster.canonical(response));
    output.write('\n');
    var bytes = ByteBuffer.wrap(output.toByteArray());
    while (bytes.hasRemaining()) channel.write(bytes);
  }

  private static void immutable(Path file, byte[] bytes) throws IOException {
    Files.write(file, bytes);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r--r--"));
  }

  private static String base64(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }

  @Override
  public void close() throws Exception {
    server.close();
    thread.interrupt();
    thread.join(5_000L);
    Files.deleteIfExists(socket);
  }
}
