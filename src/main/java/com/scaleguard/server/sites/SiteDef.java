package com.scaleguard.server.sites;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

/** A hosted site: which repository it comes from (or none: its files are uploaded), how it is built, where its files are kept, and its deploys. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SiteDef {
    public String id;
    public String name;
    /** owner/name on GitHub; empty = each version is uploaded as a zip. Fixed once the site exists. */
    public String repo;
    public String branch = "main";
    /** Folder of the project inside the repository; empty = the top. */
    public String rootDir = "";
    /** true = built by GitHub Actions; false = the files are published as they are in the repository. */
    public boolean build;
    public String installCommand = "";
    public String buildCommand = "";
    /** Folder to publish, relative to rootDir. */
    public String outputDir = "";
    /** Unknown page addresses answer index.html (single-page apps). */
    public boolean spa;
    /** local | s3. Fixed once the site exists. */
    public String storage = "local";

    /** Deploy being served, null before the first one. */
    public String live;
    /** Why the last check failed (GitHub unreachable, repository access removed); null when it worked. */
    public String error;
    /** Newest first. */
    public List<Deploy> deploys = new ArrayList<>();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Deploy {
        public String id;
        public String sha;
        public String message;
        /** building | publishing | ready | failed | superseded */
        public String status;
        public String error;
        public long at;
        public long doneAt;
        /** GitHub Actions run and attempt, for built sites */
        public String run;
        public String runUrl;
        public int files;
        public long bytes;

        boolean unfinished() {
            return "building".equals(status) || "publishing".equals(status);
        }
    }

    boolean s3() {
        return "s3".equals(storage);
    }

    boolean uploaded() {
        return repo == null || repo.isEmpty();
    }

    /** @return null if valid, else what is wrong */
    String validate() {
        rootDir = folder(rootDir);
        outputDir = folder(outputDir);
        if (name == null || name.isBlank() || name.length() > 100) return "name is required (max 100 characters)";
        if (!"local".equals(storage) && !"s3".equals(storage)) return "storage must be local or s3";
        if (uploaded()) {
            if (build) return "an uploaded site can't be built; upload the finished files";
            repo = branch = rootDir = outputDir = "";
            return null;
        }
        if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) return "choose a repository (owner/name)";
        if (branch == null || !branch.matches("[^\\s~^:?*\\[\\\\]{1,200}") || branch.contains("..")) return "enter a valid branch";
        if (rootDir == null || outputDir == null) return "folders are relative to the repository and can't contain ..";
        if (build && (buildCommand == null || buildCommand.isBlank())) return "enter a build command";
        if (build && outputDir.isEmpty()) return "enter the folder the build writes to";
        return null;
    }

    /** "/dist/" -> "dist"; null when it tries to leave the repository. */
    private static String folder(String f) {
        String s = f == null ? "" : f.trim().replaceAll("^(\\./|/)+|/+$", "");
        if (s.equals(".")) s = "";
        return ("/" + s + "/").contains("/../") || s.contains("\\") || s.contains("\n") ? null : s;
    }
}
