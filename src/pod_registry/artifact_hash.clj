(ns pod-registry.artifact-hash
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.util Base64]
           [java.util.zip ZipInputStream]))

(def max-bytes (* 1024 1024 1024))

(defn- download [url dest]
  (let [resp (http/get url {:as :stream :throw false :timeout 600000})]
    (when-not (= 200 (:status resp))
      (throw (ex-info (str "HTTP " (:status resp)) {:status (:status resp)})))
    (with-open [in ^java.io.InputStream (:body resp)
                out (io/output-stream (fs/file dest))]
      (let [digest (MessageDigest/getInstance "SHA-256")
            buf (byte-array 65536)]
        (loop [total 0]
          (let [n (.read in buf)]
            (if (neg? n)
              (str "sha256:" (.encodeToString (Base64/getEncoder) (.digest digest)))
              (let [total (+ total n)]
                (when (> total max-bytes)
                  (throw (ex-info "file exceeds 1 GiB" {})))
                (.update digest buf 0 n)
                (.write out buf 0 n)
                (recur total)))))))))

(defn- zip-entries [file]
  (with-open [zis (ZipInputStream. (io/input-stream (fs/file file)))]
    (loop [entries []]
      (if-let [entry (.getNextEntry zis)]
        (recur (conj entries (.getName entry)))
        entries))))

(defn download-info
  "Returns the :hash of the file at url as sha256:<base64>, and its zip :entries if url ends with .zip.
  Throws if the download fails or exceeds max-bytes."
  [url]
  (let [tmp (fs/create-temp-file {:suffix ".download"})]
    (try
      (let [hash (download url tmp)]
        (cond-> {:hash hash}
          (str/ends-with? url ".zip") (assoc :entries (zip-entries tmp))))
      (finally (fs/delete-if-exists tmp)))))

(defn- strip-prefix [hash]
  (str/replace (str hash) #"^sha256:" ""))

(defn check-artifact
  "Returns artifact's :url with a :status of :ok, :missing, :mismatch, :invalid-url or :unreachable.
  :ok, :missing and :mismatch include the downloaded file's zip :entries.
  :missing and :mismatch include its :actual hash."
  [{:artifact/keys [url hash]}]
  (if-not (and (string? url) (re-matches #"https://[^\s`<>]+" url))
    {:url (pr-str url) :status :invalid-url}
    (try
      (let [{actual :hash :keys [entries]} (download-info url)]
        (cond
          (nil? hash) {:url url :status :missing :actual actual :entries entries}
          (= (strip-prefix hash) (strip-prefix actual)) {:url url :status :ok :entries entries}
          :else {:url url :status :mismatch :expected (str hash) :actual actual :entries entries}))
      (catch Exception e
        {:url url :status :unreachable :error (ex-message e)}))))

(defn problems
  "Returns the check-artifact results of manifest that are not :ok."
  [manifest]
  (remove #(= :ok (:status %)) (map check-artifact (:pod/artifacts manifest))))
