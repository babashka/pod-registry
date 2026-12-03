(ns pod-registry.artifact-hash
  (:require [babashka.http-client :as http]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.util Base64]))

(def max-bytes (* 1024 1024 1024))

(defn url-hash
  "Returns the SHA-256 of the file at url as sha256:<base64>.
  Throws if the download fails or exceeds max-bytes."
  [url]
  (let [resp (http/get url {:as :stream :throw false :timeout 600000})]
    (when-not (= 200 (:status resp))
      (throw (ex-info (str "HTTP " (:status resp)) {:status (:status resp)})))
    (with-open [in ^java.io.InputStream (:body resp)]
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
                (recur total)))))))))

(defn- strip-prefix [hash]
  (str/replace (str hash) #"^sha256:" ""))

(defn check-artifact
  "Returns artifact's :url with a :status of :ok, :missing, :mismatch, :invalid-url or :unreachable.
  :missing and :mismatch include the downloaded file's :actual hash."
  [{:artifact/keys [url hash]}]
  (if-not (and (string? url) (re-matches #"https://[^\s`<>]+" url))
    {:url (pr-str url) :status :invalid-url}
    (try
      (let [actual (url-hash url)]
        (cond
          (nil? hash) {:url url :status :missing :actual actual}
          (= (strip-prefix hash) (strip-prefix actual)) {:url url :status :ok}
          :else {:url url :status :mismatch :expected (str hash) :actual actual}))
      (catch Exception e
        {:url url :status :unreachable :error (ex-message e)}))))

(defn problems
  "Returns the check-artifact results of manifest that are not :ok."
  [manifest]
  (remove #(= :ok (:status %)) (map check-artifact (:pod/artifacts manifest))))
