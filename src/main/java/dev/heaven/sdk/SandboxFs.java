package dev.heaven.sdk;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The file system of a running sandbox. Use {@link Sandbox#fs()}. A project
 * key needs the {@code files} permission.
 *
 * <pre>{@code
 * box.fs().mkdir("/work/app/logs", new SandboxOptions().parents(true));
 * box.fs().write("/work/app/input.json", input);
 * byte[] output = box.fs().read("/work/app/output.json");
 * for (var entry : box.fs().search("/work", ".log")) System.out.println(entry.path());
 * }</pre>
 *
 * <p>A relative path starts in {@code /work}, also the new path of
 * {@code rename}. {@code write} and {@code copyFromLocal} replace files of
 * the same name. {@code mkdir} and {@code rename} never replace anything.
 *
 * <p>The code {@code path_not_found} means that nothing is at the path.
 * {@code not_found} is about the sandbox, or comes from a Heaven without these
 * calls. A sandbox that was started before Heaven had them answers
 * {@code sandbox_outdated} until you stop and start it.
 *
 * <p>Every change but a copy and a {@code write} of more than 1 MiB takes an
 * {@code idempotencyKey}, and the exception of one whose answer was lost has
 * it. Send the same change with it again to find out what became of it. The
 * code {@code outcome_unknown} means that the sandbox itself did not confirm
 * the change, so it may have been made. Look at the path before you make it
 * again. The same key only gets the same answer, and a new one can make the
 * change twice. {@link HeavenException#outcomeUnknown()} is true for both.
 */
public final class SandboxFs {
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    /** The most that one request carries of a file. What is larger goes as a copy. */
    static final int ONE_REQUEST = 1024 * 1024;

    private final Sandbox sandbox;

    SandboxFs(Sandbox sandbox) {
        this.sandbox = sandbox;
    }

    /**
     * Read a file into memory, of any size that fits. A link leads to its file.
     * Throws {@code path_not_found} if nothing is there and {@code file_refused}
     * for a folder.
     *
     * <p>If a program writes to the file meanwhile, the bytes can be from before
     * and after. {@link #copyToLocal} says when that happened, and needs no
     * memory for the file.
     */
    public byte[] read(String path) {
        try {
            return sandbox.readFile(path);
        } catch (HeavenException e) {
            // This is also how Heaven refuses a file that is too large for one request.
            if (!e.code().equals("file_refused") && !e.code().equals("too_large")) throw e;
            var found = stat(path);
            if (found.kind().equals("directory")) throw FolderCopy.refuse(path, FolderCopy.IS_FOLDER);
            return FolderCopy.read(sandbox.api.client, sandbox.id(), found.path(), e);
        }
    }

    /** Write a file of any size. See {@link #write(String, byte[], SandboxOptions)}. */
    public void write(String path, byte[] data) {
        write(path, data, new SandboxOptions());
    }

    /**
     * Write a file of any size, and replace the one that is there. Nothing
     * changes until all of it has arrived. Its folder has to exist. Only root
     * can read the new file: change that with a command.
     *
     * <p>Up to 1 MiB takes only {@code idempotencyKey}, and replaces a link
     * itself. More than that goes as a copy, which takes no key and refuses to
     * write where a link is. When the answer to it was lost,
     * {@link HeavenException#outcomeUnknown()} is true. Check the file before
     * writing it again.
     */
    public void write(String path, byte[] data, SandboxOptions options) {
        if (data.length <= ONE_REQUEST) {
            sandbox.writeFile(path, data, options);
            return;
        }
        options.only();
        if (options.idempotencyKey != null) {
            throw new IllegalArgumentException("A write of more than 1 MiB takes no idempotencyKey. Leave it out, and look at the file "
                    + "if the outcome is unknown. Nothing was sent.");
        }
        FolderCopy.write(sandbox.api.client, sandbox.id(), place(path), data);
    }

    /**
     * Where a copy puts a new file. A copy follows a link, makes folders that
     * are missing and reads {@code ..} without looking at links. A write in one
     * request does none of that, so this asks the sandbox first.
     */
    private String place(String path) {
        int cut = path.lastIndexOf('/') + 1;
        String name = path.substring(cut);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) throw FolderCopy.refuse(path, "is not the path of a file");
        // The dot has the sandbox follow a link to the folder and say where it leads.
        String folder = stat(path.substring(0, cut) + ".").path();
        String target = (folder.equals("/") ? "" : folder) + "/" + name;
        String kind;
        try {
            kind = stat(target).kind();
        } catch (HeavenException e) {
            if (e.code().equals("path_not_found")) return target;
            throw e;
        }
        if (kind.equals("symlink")) {
            throw FolderCopy.refuse(path, "is a link, which a write of more than 1 MiB does not replace. Remove it first, or write to where it leads");
        }
        if (!kind.equals("file")) throw FolderCopy.refuse(path, kind.equals("directory") ? FolderCopy.IS_FOLDER : "is not a file");
        return target;
    }

    /**
     * Copy a file or a whole folder of this computer's into the sandbox, of
     * any size. The same as {@link Sandbox#upload}.
     */
    public SandboxCopy copyFromLocal(Path local, String remote) {
        return sandbox.upload(local, remote);
    }

    /**
     * Copy a file or a whole folder out of the sandbox to this computer, of
     * any size. The same as {@link Sandbox#download}.
     */
    public SandboxCopy copyToLocal(String remote, Path local) {
        return sandbox.download(remote, local);
    }

    /** What is in a folder, without what is in the folders in it. */
    public SandboxPages<SandboxEntry> list(String path) {
        return pages(fields -> Contract.fsListRequest(sandbox.id(), path, fields));
    }

    /**
     * Everything below a folder whose path from there contains {@code query}.
     * So a folder that matches brings all that is in it. The query is plain
     * text in upper and lower case as written: {@code *} stands for itself.
     */
    public SandboxPages<SandboxEntry> search(String path, String query) {
        return pages(fields -> Contract.fsSearchRequest(sandbox.id(), path, query, fields));
    }

    /** The kind and size of one path. Throws {@code path_not_found} if nothing is there. */
    public SandboxEntry stat(String path) {
        var answer = read(Contract.fsStatRequest(sandbox.id(), path));
        return entry(Fields.whole(answer, Contract.FSStat::from, r -> whole(r.entry()), "the path, kind and size of the entry").entry());
    }

    /** Whether there is anything at a path. When that is not known, this throws. */
    public boolean exists(String path) {
        var answer = read(Contract.fsExistsRequest(sandbox.id(), path));
        return Fields.whole(answer, Contract.FSExists::from, r -> r.exists() != null, "whether the path exists").exists();
    }

    /** Make a folder. Throws {@code path_exists} if something is already there. */
    public void mkdir(String path) {
        mkdir(path, new SandboxOptions());
    }

    /**
     * Make a folder. Takes {@code parents} to make the missing folders above
     * it too, and to take a folder that is already there for done.
     */
    public void mkdir(String path, SandboxOptions options) {
        change(Contract.fsMkdirRequest(sandbox.id(), path, options.only(Contract.FS_MKDIR_FIELDS)), options);
    }

    /** Remove a file, a link or an empty folder. */
    public void remove(String path) {
        remove(path, new SandboxOptions());
    }

    /** Remove a file, a link or an empty folder. A folder with something in it stays. */
    public void remove(String path, SandboxOptions options) {
        options.only();
        change(Contract.fsRemoveRequest(sandbox.id(), path), options);
    }

    /** Give a file, a folder or a link another path. Throws {@code path_exists} if something is already there. */
    public void rename(String path, String to) {
        rename(path, to, new SandboxOptions());
    }

    /** Give a file, a folder or a link another path. Throws {@code path_exists} if something is already there. */
    public void rename(String path, String to, SandboxOptions options) {
        options.only();
        change(Contract.fsRenameRequest(sandbox.id(), path, to), options);
    }

    /**
     * Replace {@code oldText} in a text file. It has to be there exactly once.
     *
     * @return the SHA-256 digest of the new content
     */
    public String edit(String path, String oldText, String newText) {
        return edit(path, oldText, newText, new SandboxOptions());
    }

    /**
     * Replace {@code oldText} in a text file. It has to be there exactly
     * once, or nothing changes. An empty {@code newText} takes it out. Takes
     * {@code expectedSha256} to change the file only if it is still the one
     * that you read.
     *
     * <p>Both texts have up to 1 MiB together, and so does the file, before and
     * after. A new file takes the old one's place, with its owner and
     * permissions. So another hard link to the old one keeps the old content.
     *
     * @return the SHA-256 digest of the new content, the {@code expectedSha256}
     *     of a next edit
     */
    public String edit(String path, String oldText, String newText, SandboxOptions options) {
        if (oldText.isEmpty()) throw new IllegalArgumentException("Give edit the text to replace. Nothing was sent.");
        var fields = options.only(Contract.FS_EDIT_FIELDS);
        // The next edit expects this digest, and could not notice with another one that someone else changed the file.
        return change(Contract.fsEditRequest(sandbox.id(), path, oldText, newText, fields), options, Contract.FSEditResult::from,
                r -> DIGEST.matcher(r.sha256()).matches(), "the digest of the new content").sha256();
    }

    private void change(Contract.Request request, SandboxOptions options) {
        change(request, options, Contract.FSChange::from, r -> true, "which sandbox it changed");
    }

    /** Send a change. An answer that is not whole leaves its outcome in doubt. */
    private <T> T change(Contract.Request request, SandboxOptions options, Function<Object, T> from, Predicate<T> whole, String what) {
        var call = new Heaven.Call(request).key(options.idempotencyKey);
        T done = Fields.wholeOrNull(sandbox.api.client.send(call), from, whole);
        if (done == null) throw call.lacks(what);
        return done;
    }

    private Map<String, Object> read(Contract.Request request) {
        return sandbox.api.client.send(request, null);
    }

    private SandboxPages<SandboxEntry> pages(Function<Map<String, Object>, Contract.Request> request) {
        return new SandboxPages<>(cursor -> {
            var answer = read(request.apply(Fields.of("cursor", cursor, "limit", Contract.MAX_PAGE)));
            var page = Fields.whole(answer, Contract.FSPage::from,
                    r -> r.entries() != null && r.entries().stream().allMatch(SandboxFs::whole), "the entries with their path, kind and size");
            // An older Heaven has only next.
            return SandboxPages.Page.of(page.entries().stream().map(SandboxFs::entry).toList(), answer, "next_cursor", "next");
        });
    }

    private static boolean whole(Contract.FSEntry entry) {
        return entry != null && entry.path() != null && entry.kind() != null && entry.size() != null;
    }

    private static SandboxEntry entry(Contract.FSEntry entry) {
        return new SandboxEntry(entry.path(), entry.kind(), entry.size());
    }
}
