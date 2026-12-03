#!/usr/bin/env bb

(ns artifact-hash
  (:require [babashka.cli :as cli]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [pod-registry.artifact-hash :as hash]
            [pod-registry.github :as gh]))

(def marker "<!-- artifact-hash -->")

(defn- code [s]
  (str "`" (str/replace (str s) "`" "'") "`"))

(defn manifest-paths
  "Returns the paths of manifests that files add or change."
  [files]
  (->> files
       (filter #(contains? #{"added" "modified" "renamed"} (:status %)))
       (map :filename)
       (filter #(re-matches #"manifests/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/manifest\.edn" %))
       (remove #(str/includes? % ".."))))

(defn problem-line [{:keys [url status actual expected error]}]
  (case status
    :missing (format "- %s: add %s" (code url) (code (format ":artifact/hash \"%s\"" actual)))
    :mismatch (format "- %s: %s is %s, the download has %s" (code url) (code ":artifact/hash") (code expected) (code actual))
    :unreachable (format "- %s: download failed: %s" (code url) (code error))
    :invalid-url (format "- %s: %s is not an https URL" (code url) (code ":artifact/url"))))

(defn manifest-problems
  "Returns a map of manifest path to its problem lines, for manifests with problems."
  [pr paths]
  (into (sorted-map)
        (keep (fn [path]
                (let [lines (try (map problem-line (hash/problems (edn/read-string (gh/file-at pr path))))
                                 (catch Exception e
                                   [(str "- manifest is not valid EDN: " (code (ex-message e)))]))]
                  (when (seq lines) [path lines]))))
        paths))

(defn comment-body [problems]
  (if (empty? problems)
    (str marker "\nEvery artifact has a matching `:artifact/hash`.")
    (str marker "\nEvery artifact needs an `:artifact/hash` that matches its download.\n"
         (str/join (for [[path lines] problems]
                     (str "\n" (code path) "\n" (str/join "\n" lines) "\n"))))))

(defn existing-comment [number]
  (->> (apply concat (gh/api-json "--paginate" "--slurp"
                                  (format "repos/%s/issues/%s/comments?per_page=100" gh/repo number)))
       (filter #(and (= "github-actions[bot]" (-> % :user :login))
                     (str/starts-with? (:body %) marker)))
       first))

(defn upsert-comment [number body has-problems]
  (let [existing (existing-comment number)]
    (cond
      (and existing (not= body (:body existing)))
      (gh/api "-X" "PATCH" (format "repos/%s/issues/comments/%s" gh/repo (:id existing)) "-f" (str "body=" body))
      (and (not existing) has-problems)
      (gh/api (format "repos/%s/issues/%s/comments" gh/repo number) "-f" (str "body=" body)))))

(def cli-spec
  {:pr {:desc "PR number"
        :coerce :string
        :default (System/getenv "PR_NUMBER")
        :default-desc "$PR_NUMBER"}
   :dry-run {:desc "Print the comment without posting it"
             :coerce :boolean}})

(defn -main [& args]
  (let [{number :pr :keys [dry-run]} (cli/parse-opts args {:spec cli-spec
                                                           :args->opts [:pr]
                                                           :require [:pr]})
        pr (gh/pr number)
        paths (manifest-paths (gh/pr-files number))
        problems (manifest-problems pr paths)
        body (comment-body problems)]
    (println body)
    (when (seq paths)
      (when-not dry-run
        (upsert-comment number body (seq problems)))
      (when (seq problems)
        (System/exit 1)))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
