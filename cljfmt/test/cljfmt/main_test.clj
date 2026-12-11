(ns cljfmt.main-test
  (:require [cljfmt.config :as config]
            [cljfmt.main :as main]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.cli :as cli]))

(defn- parse-opts [& args]
  (cli/parse-opts args (#'main/cli-options config/default-config)))

(deftest test-max-line-length
  (testing "takes the line length as its value"
    (let [{:keys [options arguments errors]}
          (parse-opts "--reflow-comments" "--max-line-length" "36" "fix" "src")]
      (is (nil? errors))
      (is (= ["fix" "src"] arguments))
      (is (= 36 (:max-line-length options)))
      (is (true? (:reflow-comments? options)))))
  (testing "defaults to the configured line length"
    (is (= (:max-line-length config/default-config)
           (:max-line-length (:options (parse-opts "fix" "src"))))))
  (testing "rejects values that are not positive integers"
    (is (some? (:errors (parse-opts "--max-line-length" "wide" "fix"))))
    (is (some? (:errors (parse-opts "--max-line-length" "0" "fix"))))))
