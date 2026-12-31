package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/** A bare, per-verdict object store. No checkout, filters, shell, push credentials or working copy of the owner. */
@Component
class DevelopmentGit {
    private final Path root;

    DevelopmentGit(@Value("${assistant.project.development-root:./project-work}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    record Target(UUID review, int number, int revision, long decision, String base, String parent) {
        String branch() { return "agent/issue-" + number + "-r" + revision + "-d" + decision; }
        String ref() { return Constants.R_HEADS + branch(); }
        String directory() { return review + ".git"; }
    }

    String origin(String repository) {
        if (!GitHubIssues.validRepository(repository)) throw conflict();
        return "https://github.com/" + repository + ".git";
    }

    Map<String,String> load(Target target, String repository) throws IOException, GitAPIException {
        var path = root.resolve(target.directory());
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(path)) throw conflict();
        Files.createDirectories(path);
        try (var git = Git.init().setBare(true).setDirectory(path.toFile()).call()) {
            var repo = git.getRepository();
            if (!repo.isBare()) throw conflict();
            var ref = repo.exactRef(target.ref());
            if (ref == null) {
                if (!target.parent().equals(target.base())) throw conflict();
                git.fetch().setRemote(origin(repository)).setTimeout(40).setDepth(1)
                        .setRefSpecs(new RefSpec("+HEAD:refs/remotes/source/base")).call();
                if (!ObjectId.fromString(target.base()).equals(repo.resolve("refs/remotes/source/base"))) throw conflict();
                var update = repo.updateRef(target.ref());
                update.setExpectedOldObjectId(ObjectId.zeroId());
                update.setNewObjectId(ObjectId.fromString(target.base()));
                if (update.update() != RefUpdate.Result.NEW) throw conflict();
            }
            if (!ObjectId.fromString(target.parent()).equals(repo.resolve(target.ref()))) throw conflict();
            var files = new TreeMap<String,String>();
            int size = 0;
            try (var walk = new RevWalk(repo); var tree = new TreeWalk(repo)) {
                tree.addTree(walk.parseCommit(ObjectId.fromString(target.parent())).getTree());
                tree.setRecursive(true);
                while (tree.next()) {
                    String pathName = tree.getPathString();
                    if (!DevelopmentPatch.writable(pathName)) continue;
                    if (!tree.getFileMode(0).equals(FileMode.REGULAR_FILE)) throw conflict();
                    var blob = repo.open(tree.getObjectId(0), Constants.OBJ_BLOB);
                    if (blob.getSize() > 64000 || (size += (int) blob.getSize()) > 2_000_000 || files.size() >= 500) throw conflict();
                    String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(blob.getBytes())).toString();
                    if (!DevelopmentPatch.safe(content)) throw conflict();
                    files.put(pathName, content);
                }
            }
            return files;
        }
    }

    record Diff(Map<String,String> before, Map<String,String> after) {}

    void requireTip(Target target) {
        try (var git = Git.open(root.resolve(target.directory()).toFile())) {
            checkTip(target, git);
        } catch (IOException ex) {
            throw conflict();
        }
    }

    private void checkTip(Target target, Git git) throws IOException {
        var repo = git.getRepository();
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(root.resolve(target.directory()))
                || !repo.isBare() || !ObjectId.fromString(target.parent()).equals(repo.resolve(target.ref()))) {
            throw conflict();
        }
    }

    // Walk the complete base-to-tip delta, including earlier steps. Reject unsupported changes
    // instead of silently omitting them from a successful review.
    Diff diff(Target target) {
        try (var git = Git.open(root.resolve(target.directory()).toFile());
             var walk = new RevWalk(git.getRepository()); var tree = new TreeWalk(git.getRepository())) {
            checkTip(target, git);
            var base = walk.parseCommit(ObjectId.fromString(target.base()));
            var tip = walk.parseCommit(ObjectId.fromString(target.parent()));
            if (!walk.isMergedInto(base,tip)) throw conflict();
            tree.addTree(base.getTree());
            tree.addTree(tip.getTree());
            tree.setRecursive(true);
            tree.setFilter(org.eclipse.jgit.treewalk.filter.TreeFilter.ANY_DIFF);
            var before = new TreeMap<String,String>();
            var after = new TreeMap<String,String>();
            long total = 0;
            while (tree.next()) {
                var name = tree.getPathString();
                if (!DevelopmentPatch.writable(name) || after.size() >= 500) throw conflict();
                for (int side=0; side<2; side++) {
                    if (side==0 && tree.getFileMode(side).equals(FileMode.MISSING)) continue;
                    if (!tree.getFileMode(side).equals(FileMode.REGULAR_FILE)) throw conflict();
                    var blob = git.getRepository().open(tree.getObjectId(side), Constants.OBJ_BLOB);
                    if (blob.getSize()>64000 || (total+=blob.getSize())>4_000_000) throw conflict();
                    String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(blob.getBytes())).toString();
                    if (!DevelopmentPatch.safe(content)) throw conflict();
                    (side==0 ? before : after).put(name,content);
                }
            }
            if (after.isEmpty()) throw conflict();
            return new Diff(before,after);
        } catch (IOException ex) {
            throw conflict();
        }
    }

    // Create an unreachable object first. Only the transaction accepting the result advances the branch.
    String prepare(Target target, int turn, DevelopmentPatch patch) throws IOException {
        return prepare(target, turn, patch, 0);
    }

    String prepare(Target target, int turn, DevelopmentPatch patch, int fix) throws IOException {
        try (var git = Git.open(root.resolve(target.directory()).toFile());
             var walk = new RevWalk(git.getRepository()); var insert = git.getRepository().newObjectInserter()) {
            var parent = walk.parseCommit(ObjectId.fromString(target.parent()));
            var index = DirCache.read(walk.getObjectReader(), parent.getTree());
            var edit = index.editor();
            var seen = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
            for (int i = 0; i < index.getEntryCount(); i++) seen.add(index.getEntry(i).getPathString());
            for (var entry : patch.changes().entrySet()) {
                String name = entry.getKey();
                if (!DevelopmentPatch.writable(name) || (seen.contains(name) && index.getEntry(name) == null)) throw conflict();
                for (String other : seen) {
                    if (other.regionMatches(true, 0, name + "/", 0, name.length() + 1)
                            || name.regionMatches(true, 0, other + "/", 0, other.length() + 1)) throw conflict();
                }
                seen.add(name);
                var id = insert.insert(Constants.OBJ_BLOB, entry.getValue().getBytes(StandardCharsets.UTF_8));
                edit.add(new DirCacheEditor.PathEdit(name) {
                    @Override public void apply(DirCacheEntry file) {
                        file.setFileMode(FileMode.REGULAR_FILE);
                        file.setObjectId(id);
                    }
                });
            }
            edit.finish();
            var commit = new CommitBuilder();
            commit.setTreeId(index.writeTree(insert));
            if (commit.getTreeId().equals(parent.getTree())) throw DevelopmentPatch.reject("UNCHANGED · дерево Git не изменилось.");
            commit.setParentId(parent);
            var identity = new PersonIdent("Project assistant", "assistant@localhost");
            commit.setAuthor(identity);
            commit.setCommitter(identity);
            commit.setMessage("Issue #" + target.number() + " · step " + turn
                    + (fix>0 ? " · repair " + fix : "") + "\n\n" + patch.summary());
            String sha = insert.insert(commit).name();
            insert.flush();
            return sha;
        }
    }

    void advance(Target target, String sha) {
        try (var git = Git.open(root.resolve(target.directory()).toFile())) {
            var update = git.getRepository().updateRef(target.ref());
            update.setExpectedOldObjectId(ObjectId.fromString(target.parent()));
            update.setNewObjectId(ObjectId.fromString(sha));
            if (update.update() != RefUpdate.Result.FAST_FORWARD) throw conflict();
        } catch (IOException e) {
            throw conflict();
        }
    }

    // The bootstrap workflow may run on push/PR only in its inspected edition. Further
    // workflow changes must be reviewed outside the automated publishing path.
    private static final String BOOTSTRAP_WORKFLOW="088203740de81d5ed42e31bdd6d00e2ce9e8eebb";

    record DeliveryTree(String tree, boolean changedChecks) {}

    DeliveryTree inspect(Target target) {
        var changes=diff(target);
        try (var git=Git.open(root.resolve(target.directory()).toFile());
             var walk=new RevWalk(git.getRepository())) {
            checkTip(target,git);
            var tip=walk.parseCommit(ObjectId.fromString(target.parent()));
            try(var workflow=TreeWalk.forPath(git.getRepository(),QualityGate.WORKFLOW,tip.getTree())) {
                QualityGate.require(workflow!=null && workflow.getFileMode(0).equals(FileMode.REGULAR_FILE),
                        "Нет штатного workflow проверок PR.");
                for(String path : changes.after().keySet()) if(path.startsWith(".github/workflows/")) {
                    QualityGate.require(path.equals(QualityGate.WORKFLOW) && !changes.before().containsKey(path)
                            && target.number()==1 && BOOTSTRAP_WORKFLOW.equals(workflow.getObjectId(0).name()),
                            "Изменение workflow требует независимого допуска владельца до публикации.");
                }
            }
            boolean changed=changes.after().keySet().stream().anyMatch(path -> path.startsWith(".github/")
                    || path.startsWith("scripts/") || path.startsWith("tests/Client/check")
                    || path.endsWith(".runsettings") || path.endsWith(".targets") || path.endsWith(".props")
                    || path.endsWith(".csproj") || path.equals("global.json"));
            return new DeliveryTree(tip.getTree().name(),changed);
        } catch (IOException e) { throw conflict(); }
    }

    void publish(Target target,String repository,String token) {
        try(var git=Git.open(root.resolve(target.directory()).toFile())) {
            checkTip(target,git);
            var credentials=new org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider("x-access-token",token);
            try {
                var results=git.push().setRemote(origin(repository)).setTimeout(45)
                        .setCredentialsProvider(credentials)
                        .setRefLeaseSpecs(new org.eclipse.jgit.transport.RefLeaseSpec(target.ref(),ObjectId.zeroId().name()))
                        .setRefSpecs(new RefSpec(target.parent()+":"+target.ref())).call();
                for(var result:results) {
                    var update=result.getRemoteUpdate(target.ref());
                    if(update==null) continue;
                    switch(update.getStatus()) {
                        case OK,UP_TO_DATE -> { return; }
                        default -> throw new QualityGate.Hold("Ветка уже занята или GitHub запретил публикацию.");
                    }
                }
                throw new DeliveryGitHub.Unavailable();
            } finally { credentials.clear(); }
        } catch(IOException|GitAPIException e) {
            throw new DeliveryGitHub.Unavailable();
        }
    }

    static ContractException conflict() {
        return new ContractException(new ErrorInfo(ErrorCode.CONFLICT, "База или ветка разработки изменилась.", false));
    }
}
