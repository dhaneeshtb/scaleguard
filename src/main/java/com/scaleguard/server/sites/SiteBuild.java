package com.scaleguard.server.sites;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Guesses how a repository is built, and writes the GitHub Actions workflow that does it. */
final class SiteBuild {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Dependency → {name, output folder, single-page app}. First match wins, so frameworks come before the tools they use. */
    private static final Map<String, String[]> FRAMEWORKS = new LinkedHashMap<>();

    static {
        FRAMEWORKS.put("next", new String[]{"Next.js", "out", ""});
        FRAMEWORKS.put("nuxt", new String[]{"Nuxt", ".output/public", ""});
        FRAMEWORKS.put("astro", new String[]{"Astro", "dist", ""});
        FRAMEWORKS.put("gatsby", new String[]{"Gatsby", "public", ""});
        FRAMEWORKS.put("@docusaurus/core", new String[]{"Docusaurus", "build", ""});
        FRAMEWORKS.put("vitepress", new String[]{"VitePress", ".vitepress/dist", ""});
        FRAMEWORKS.put("@11ty/eleventy", new String[]{"Eleventy", "_site", ""});
        FRAMEWORKS.put("@sveltejs/kit", new String[]{"SvelteKit", "build", ""});
        FRAMEWORKS.put("react-scripts", new String[]{"Create React App", "build", "spa"});
        FRAMEWORKS.put("@vue/cli-service", new String[]{"Vue CLI", "dist", "spa"});
        FRAMEWORKS.put("vite", new String[]{"Vite", "dist", "spa"});
    }

    private SiteBuild() {}

    /** Suggested settings from the names in the project folder and its package.json (null when there is none). */
    static Map<String, Object> detect(Set<String> names, String packageJson) throws java.io.IOException {
        Map<String, Object> o = new LinkedHashMap<>();
        JsonNode p = packageJson == null ? null : JSON.readTree(packageJson);
        String script = p == null ? null : p.path("scripts").has("generate") && p.path("dependencies").has("nuxt") ? "generate"
                : p.path("scripts").has("build") ? "build" : null;
        o.put("build", script != null);
        o.put("framework", script == null ? "Plain files" : "Node.js project");
        o.put("installCommand", "");
        o.put("buildCommand", "");
        o.put("outputDir", "");
        o.put("spa", false);
        if (script == null) return o;
        String tool = "npm", install = "npm install";
        if (names.contains("pnpm-lock.yaml")) {
            tool = "pnpm";
            install = "npm install -g --force corepack && corepack enable && pnpm install --frozen-lockfile";
        } else if (names.contains("yarn.lock")) {
            tool = "yarn";
            install = "npm install -g --force corepack && corepack enable && yarn install";
        } else if (names.contains("bun.lock") || names.contains("bun.lockb")) {
            tool = "bun";
            install = "npm install -g bun && bun install --frozen-lockfile";
        } else if (names.contains("package-lock.json")) {
            install = "npm ci";
        }
        o.put("installCommand", install);
        o.put("buildCommand", tool + " run " + script);
        o.put("outputDir", "dist");
        for (Map.Entry<String, String[]> f : FRAMEWORKS.entrySet()) {
            if (p.path("dependencies").has(f.getKey()) || p.path("devDependencies").has(f.getKey())) {
                o.put("framework", f.getValue()[0]);
                o.put("outputDir", f.getValue()[1]);
                o.put("spa", !f.getValue()[2].isEmpty());
                if (f.getKey().equals("next")) o.put("note", "Next.js needs output: 'export' in next.config, because sites are static files.");
                if (f.getKey().equals("@sveltejs/kit")) o.put("note", "SvelteKit needs @sveltejs/adapter-static, because sites are static files.");
                break;
            }
        }
        return o;
    }

    static String workflowFile(SiteDef s) {
        return "scaleguard-" + s.id.substring(0, 8) + ".yml";
    }

    static String artifact(SiteDef s) {
        return "scaleguard-" + s.id.substring(0, 8);
    }

    static String workflow(SiteDef s) {
        String dir = s.rootDir.isEmpty() ? "." : s.rootDir;
        StringBuilder y = new StringBuilder();
        y.append("# Added by ScaleGuard. Changing the site's build settings in ScaleGuard rewrites this file.\n");
        y.append("name: ScaleGuard deploy\non:\n  push:\n    branches: [").append(q(s.branch)).append("]\n  workflow_dispatch:\n");
        y.append("permissions:\n  contents: read\nconcurrency:\n  group: ").append(artifact(s)).append("\n  cancel-in-progress: true\n");
        y.append("jobs:\n  build:\n    runs-on: ubuntu-latest\n    timeout-minutes: 30\n    defaults:\n      run:\n        working-directory: ").append(q(dir)).append("\n");
        y.append("    steps:\n      - uses: actions/checkout@v7\n      - uses: actions/setup-node@v7\n        with:\n          node-version: lts/*\n          package-manager-cache: false\n");
        if (s.installCommand != null && !s.installCommand.isBlank()) y.append("      - run: ").append(q(s.installCommand)).append("\n");
        y.append("      - run: ").append(q(s.buildCommand)).append("\n");
        y.append("      - uses: actions/upload-artifact@v7\n        with:\n          name: ").append(artifact(s));
        y.append("\n          path: ").append(q((s.rootDir.isEmpty() ? "" : s.rootDir + "/") + s.outputDir));
        y.append("\n          if-no-files-found: error\n          include-hidden-files: true\n          retention-days: 7\n");
        return y.toString();
    }

    /** A JSON string is a valid double-quoted YAML string, so nothing typed in a setting can change the file's structure. */
    private static String q(String v) {
        try {
            return JSON.writeValueAsString(v);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
