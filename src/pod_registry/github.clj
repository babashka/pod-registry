(ns pod-registry.github
  (:refer-clojure :exclude [pr])
  (:require [babashka.process :refer [shell]]
            [clojure.data.json :as json]))

(def repo (or (System/getenv "GITHUB_REPOSITORY") "babashka/pod-registry"))

(defn api [& args]
  (:out (apply shell {:out :string} "gh" "api" args)))

(defn api-json [& args]
  (json/read-str (apply api args) :key-fn keyword))

(defn pr [number]
  (api-json (format "repos/%s/pulls/%s" repo number)))

(defn pr-files [number]
  (apply concat (api-json "--paginate" "--slurp" (format "repos/%s/pulls/%s/files?per_page=100" repo number))))

(defn file-at
  "Returns the content of path in pr's head commit."
  [pr path]
  (api "-H" "Accept: application/vnd.github.raw"
       (format "repos/%s/contents/%s?ref=%s" (-> pr :head :repo :full_name) path (-> pr :head :sha))))
