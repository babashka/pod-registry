#!/usr/bin/env bb

(ns auto-merge-datahike
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [pod-registry.artifact-hash :as hash]
            [pod-registry.github :as gh]))

(defn changed-lines [patch]
  (let [lines (str/split-lines (or patch ""))]
    {:removed (keep #(when (str/starts-with? % "-") (subs % 1)) lines)
     :added (keep #(when (str/starts-with? % "+") (subs % 1)) lines)}))

(defn load-pod-line [version]
  (format "(pods/load-pod 'replikativ/datahike \"%s\")" version))

(def manifest-dir "manifests/replikativ/datahike")

(defn- version-key [v]
  (mapv parse-long (str/split v #"\.")))

(defn- version< [a b]
  (let [n (max (count a) (count b))
        pad #(into % (repeat (- n (count %)) 0))]
    (neg? (compare (pad a) (pad b)))))

(defn previous-manifest
  "Returns the manifest in manifest-dir with the highest version below version, or nil if absent."
  [version]
  (when-let [previous (->> (fs/list-dir manifest-dir)
                           (map (comp str fs/file-name))
                           (filter #(re-matches #"[0-9]+(\.[0-9]+)*" %))
                           (filter #(version< (version-key %) (version-key version)))
                           (sort-by version-key version<)
                           last)]
    (edn/read-string (slurp (str manifest-dir "/" previous "/manifest.edn")))))

(defn- platforms [manifest]
  (frequencies (map (juxt :os/name :os/arch) (:pod/artifacts manifest))))

(defn- executables [manifest]
  (into {} (map (juxt (juxt :os/name :os/arch) :artifact/executable)) (:pod/artifacts manifest)))

(def unchanged-keys [:pod/description :pod/license :pod/example :pod/language])

(defn check-pr
  "Returns nil if pr only adds a Datahike pod version, or the reason it does not.
  fetch-manifest returns the content of a path in pr.
  previous-manifest returns the manifest of the highest version below a version, or nil if absent."
  [pr files fetch-manifest previous-manifest]
  (let [by-name (into {} (map (juxt :filename identity)) files)
        manifest-files (filter #(re-matches #"manifests/replikativ/datahike/[^/]+/manifest\.edn" (:filename %)) files)
        manifest-file (first manifest-files)
        version (some->> manifest-file :filename (re-matches #"manifests/replikativ/datahike/([^/]+)/manifest\.edn") second)
        example (changed-lines (:patch (by-name "examples/datahike.clj")))
        readme (changed-lines (:patch (by-name "README.md")))
        old-version (some->> (first (:removed example))
                             (re-matches #"\(pods/load-pod 'replikativ/datahike \"([^\"]+)\"\)")
                             second)]
    (cond
      (not= "TimoKramer" (-> pr :user :login)) "author is not TimoKramer"
      (not= "replikativ/pod-registry" (-> pr :head :repo :full_name)) "head repo is not replikativ/pod-registry"
      (not= "master" (-> pr :base :ref)) "base branch is not master"
      (not= 3 (count files)) "PR does not change exactly 3 files"
      (not (and (by-name "README.md") (by-name "examples/datahike.clj") (= 1 (count manifest-files))))
      "PR changes files other than README.md, examples/datahike.clj and one Datahike manifest"
      (not= "added" (:status manifest-file)) "manifest is not a new file"
      (not (re-matches #"[0-9]+(\.[0-9]+)*" version)) (str "invalid version: " version)
      (not (and (= 1 (count (:removed example)) (count (:added example)))
                old-version
                (= [(load-pod-line version)] (:added example))))
      "examples/datahike.clj change is not a version bump"
      (not (and (= 1 (count (:removed readme)) (count (:added readme)))
                (str/starts-with? (first (:added readme)) "| [replikativ/datahike](")
                (str/includes? (first (:removed readme)) (str "| " old-version " |"))
                (= (first (:added readme))
                   (str/replace (first (:removed readme))
                                (str "| " old-version " |")
                                (str "| " version " |")))))
      "README.md change is not a version bump"
      :else
      (let [manifest (edn/read-string (fetch-manifest (:filename manifest-file)))
            url-prefix (format "https://github.com/replikativ/datahike/releases/download/%s/" version)]
        (cond
          (not= 'replikativ/datahike (:pod/name manifest)) "manifest :pod/name is not replikativ/datahike"
          (not= version (:pod/version manifest)) "manifest :pod/version does not match its directory"
          (empty? (:pod/artifacts manifest)) "manifest has no artifacts"
          (not (every? #(let [url (str (:artifact/url %))]
                          (and (str/starts-with? url url-prefix)
                               (re-matches #"[A-Za-z0-9_-][A-Za-z0-9_.-]*" (subs url (count url-prefix)))
                               (not (str/includes? url ".."))))
                       (:pod/artifacts manifest)))
          (str "manifest artifact URL not under " url-prefix)
          :else
          (let [previous (previous-manifest version)]
            (cond
              (nil? previous) "no previous Datahike manifest"
              (not= (set (keys manifest)) (set (keys previous)))
              (str "manifest keys differ from " (:pod/version previous))
              (not= (select-keys manifest unchanged-keys) (select-keys previous unchanged-keys))
              (str "manifest description, license, example or language differs from " (:pod/version previous))
              (not= (platforms manifest) (platforms previous))
              (str "manifest platforms differ from " (:pod/version previous))
              (not= (executables manifest) (executables previous))
              (str "manifest executables differ from " (:pod/version previous))
              :else
              (some (fn [[artifact {:keys [url status entries]}]]
                      (cond
                        (not= :ok status)
                        (str "artifact hash check failed for " url ": " (name status))
                        (not (some #{(:artifact/executable artifact)} entries))
                        (str url " does not contain " (:artifact/executable artifact))))
                    (map (juxt identity hash/check-artifact) (:pod/artifacts manifest))))))))))

(def cli-spec
  {:pr {:desc "PR number"
        :coerce :string
        :default (System/getenv "PR_NUMBER")
        :default-desc "$PR_NUMBER"}
   :dry-run {:desc "Check without merging"
             :coerce :boolean}})

(defn -main [& args]
  (let [{number :pr :keys [dry-run]} (cli/parse-opts args {:spec cli-spec
                                                           :args->opts [:pr]
                                                           :require [:pr]})
        pr (gh/pr number)
        files (gh/pr-files number)
        head-sha (-> pr :head :sha)]
    (if-let [reason (check-pr pr files #(gh/file-at pr %) previous-manifest)]
      (println (format "Not merging #%s: %s" number reason))
      (do (println (format "Merging #%s at %s" number head-sha))
          (when-not dry-run
            (shell "gh" "pr" "merge" number "--repo" gh/repo "--merge" "--match-head-commit" head-sha))))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
