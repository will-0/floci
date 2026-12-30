package io.floci.aws.services.textract;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ContainerTeardown;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.core.common.docker.StreamingDocker;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * Reads a document's words from its pixels with Tesseract, as Textract reads them: a PDF's pages are drawn
 * first. The tools run in one helper container (Tesseract, Poppler and fonts), started on the first read;
 * each read copies the document in and runs Floci's {@code textract/textract-ocr.sh} on it.
 */
@ApplicationScoped
public class TextractDocumentReader implements ContainerTeardown {

    static final String DEFAULT_IMAGE = "floci/textract-ocr:local";
    private static final String SCRIPT = script();

    /** A word in reading order: its line is unique within its page; the box is in page fractions. */
    record Word(int page, String line, double left, double top, double width, double height,
                double confidence, String text) {}

    private final EmulatorConfig config;
    private final DockerClient docker;
    private final DockerClient streamingDocker;
    private final ContainerBuilder builder;
    private final ContainerLifecycleManager lifecycle;
    /** Tesseract takes a core a page: a burst of calls waits here rather than slowing every read. */
    private final Semaphore reads = new Semaphore(Runtime.getRuntime().availableProcessors(), true);
    private String containerId;

    @Inject
    public TextractDocumentReader(EmulatorConfig config, DockerClient docker,
                                  @StreamingDocker DockerClient streamingDocker, ContainerBuilder builder,
                                  ContainerLifecycleManager lifecycle) {
        this.config = config;
        this.docker = docker;
        this.streamingDocker = streamingDocker;
        this.builder = builder;
        this.lifecycle = lifecycle;
    }

    public boolean enabled() {
        return settings().enabled();
    }

    /** The document's words, or UnsupportedDocumentException when it is not a PNG, JPEG, TIFF or PDF it can read. */
    public List<Word> read(byte[] document) {
        if (!supported(document)) {
            throw unsupported();
        }
        String container = container();
        String name = UUID.randomUUID().toString();
        RetryingTarCopier.copyBytes(docker, container, "/tmp", name, document, 0644);
        ContainerExec.Result result;
        try {
            reads.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("InternalServerError", "Interrupted.", 500);
        }
        try {
            result = ContainerExec.run(docker, streamingDocker, container,
                    new String[] {"sh", "-c", SCRIPT, "textract-ocr", "/tmp/" + name}, List.of(),
                    settings().timeoutSeconds());
        } finally {
            reads.release();
        }
        if (result.timedOut()) {
            throw new AwsException("ThrottlingException", "Document text detection timed out.", 400);
        }
        if (result.exitCode() != 0) {
            throw new AwsException("BadDocumentException", "Unable to read the document.", 400);
        }
        return parse(result.stdout());
    }

    /** The helper's output: one word a row, tab-separated, its text last. */
    static List<Word> parse(String rows) {
        List<Word> words = new ArrayList<>();
        for (String row : rows.split("\n")) {
            String[] field = row.split("\t", 8);
            if (field.length == 8 && !field[7].isBlank()) {
                words.add(new Word(Integer.parseInt(field[0]), field[1], Double.parseDouble(field[2]),
                        Double.parseDouble(field[3]), Double.parseDouble(field[4]), Double.parseDouble(field[5]),
                        Math.max(0, Double.parseDouble(field[6])), field[7].strip()));
            }
        }
        return words;
    }

    private static String script() {
        try (InputStream script = TextractDocumentReader.class.getResourceAsStream("/textract/textract-ocr.sh")) {
            if (script == null) {
                throw new IOException("not on the classpath");
            }
            return new String(script.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Floci's textract-ocr script is missing", e);
        }
    }

    static boolean supported(byte[] bytes) {
        return startsWith(bytes, 0x25, 0x50, 0x44, 0x46)            // %PDF
                || startsWith(bytes, 0x89, 0x50, 0x4E, 0x47)        // PNG
                || startsWith(bytes, 0xFF, 0xD8, 0xFF)              // JPEG
                || startsWith(bytes, 0x49, 0x49, 0x2A, 0x00)        // TIFF, little-endian
                || startsWith(bytes, 0x4D, 0x4D, 0x00, 0x2A);       // TIFF, big-endian
    }

    static AwsException unsupported() {
        return new AwsException("UnsupportedDocumentException", "Request has unsupported document format", 400);
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes == null || bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private synchronized String container() {
        if (containerId != null && lifecycle.isContainerRunning(containerId)) {
            return containerId;
        }
        LocallyBuiltHelperImage.ensureBuilt(docker, builder, settings().image(), DEFAULT_IMAGE,
                "/docker/textract-ocr.Dockerfile");
        String name = ContainerStorageHelper.dockerName(config, "textract-ocr");
        lifecycle.removeIfExistsStrict(name);
        containerId = lifecycle.createAndStart(builder.newContainer(settings().image())
                .withName(name)
                .withDockerNetwork(Optional.empty())
                .withLogRotation()
                .build()).containerId();
        return containerId;
    }

    private EmulatorConfig.TextractOcrConfig settings() {
        return config.services().textract().ocr();
    }

    @Override
    public synchronized void stopManagedContainers() {
        if (containerId != null) {
            lifecycle.stopAndRemove(containerId, null);
            containerId = null;
        }
    }

    @PreDestroy
    void shutdown() {
        stopManagedContainers();
    }
}
