package dynamo.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dynamo.util.AtomicFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * The names of the sorted files in use. The list is replaced in one step, so a crash during a flush or a compaction leaves
 * either the old files or the new ones in use, never a mix.
 */
final class FileList {
    private static final String NAME = "files.json";
    private static final String SUFFIX = ".sorted";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path folder;
    private long nextNumber;

    /** The form on disk. Files are listed from oldest to newest. */
    private record Content(long nextNumber, List<String> files) {}

    private FileList(Path folder, long nextNumber) {
        this.folder = folder;
        this.nextNumber = nextNumber;
    }

    /** A loaded list, and the files it names. */
    record Loaded(FileList list, List<Path> files) {}

    /**
     * Reads the list, and deletes files that it does not name.
     *
     * @throws IOException if the folder cannot be read, or the list or a file it names is missing or damaged
     */
    static Loaded load(Path folder) throws IOException {
        Files.createDirectories(folder);
        Path file = folder.resolve(NAME);
        Content content;
        try {
            content = Files.exists(file)
                    ? JSON.readValue(Files.readAllBytes(file), Content.class) : new Content(1, List.of());
        } catch (JsonProcessingException e) {
            throw new CorruptDataException(file + " is damaged: " + e.getOriginalMessage());
        }
        try (Stream<Path> found = Files.list(folder)) {
            for (Path path : found.toList()) {
                String name = path.getFileName().toString();
                if (name.endsWith(".tmp") || (name.endsWith(SUFFIX) && !content.files().contains(name))) {
                    Files.delete(path);
                }
            }
        }
        return new Loaded(new FileList(folder, content.nextNumber()),
                content.files().stream().map(folder::resolve).toList());
    }

    /** Returns a name that was never used before. */
    synchronized Path newFile() {
        return folder.resolve("%08d%s".formatted(nextNumber++, SUFFIX));
    }

    /** Puts a new list into use. It is safely on disk when this returns. */
    synchronized void replace(List<SortedFile> files) throws IOException {
        Content content = new Content(nextNumber, files.stream().map(SortedFile::name).toList());
        AtomicFiles.replace(folder.resolve(NAME), JSON.writeValueAsBytes(content));
    }
}
