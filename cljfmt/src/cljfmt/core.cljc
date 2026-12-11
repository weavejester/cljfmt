(ns cljfmt.core
  #?(:clj (:refer-clojure :exclude [reader-conditional?]))
  (:require #?(:clj [clojure.java.io :as io])
            [clojure.string :as str]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as p]
            [rewrite-clj.zip :as z])
  #?(:clj (:import java.util.regex.Pattern)
     :cljs (:require-macros [cljfmt.core :refer [read-resource]])))

#?(:clj (def read-resource* (comp read-string slurp io/resource)))
#?(:clj (defmacro read-resource [path] `'~(read-resource* path)))

(def includes?
  #?(:clj  (fn [^String a ^String b] (.contains a b))
     :cljs str/includes?))

#?(:clj
   (defn- find-all [zloc p?]
     (loop [matches []
            zloc zloc]
       (if-let [zloc (z/find-next zloc z/next* p?)]
         (recur (conj matches zloc)
                (z/next* zloc))
         matches))))

(defn- edit-all
  ([zloc p? f]
   (edit-all zloc p? f z/next*))
  ([zloc p? f nextf]
   (loop [zloc (if (p? zloc) (f zloc) zloc)]
     (if-let [zloc (z/find-next zloc nextf p?)]
       (recur (f zloc))
       zloc))))

(defn- transform [form zf & args]
  (z/root (apply zf (z/of-node form) args)))

(defn root? [zloc]
  (nil? (z/up* zloc)))

(defn- top? [zloc]
  (some-> zloc z/up root?))

(defn- root [zloc]
  (if (root? zloc) zloc (recur (z/up zloc))))

(defn- clojure-whitespace? [zloc]
  (z/whitespace? zloc))

(defn- unquote? [zloc]
  (and zloc (= (n/tag (z/node zloc)) :unquote)))

(defn- deref? [zloc]
  (and zloc (= (n/tag (z/node zloc)) :deref)))

(defn- unquote-deref? [zloc]
  (and (deref? zloc)
       (unquote? (z/up* zloc))))

(defn- comment? [zloc]
  (some-> zloc z/node n/comment?))

(defn- surrounding-whitespace? [zloc]
  (and (not (top? zloc))
       (clojure-whitespace? zloc)
       (or (and (nil? (z/left* zloc))
                ;; don't convert ~ @ to ~@
                (not (unquote-deref? (z/right* zloc)))
                ;; ignore space before comments
                (not (comment? (z/right* zloc))))
           (nil? (z/skip z/right* clojure-whitespace? zloc)))))

(defn remove-surrounding-whitespace [form]
  (transform form edit-all surrounding-whitespace? z/remove*))

(defn- element? [zloc]
  (and zloc (not (z/whitespace-or-comment? zloc))))

(defn- reader-macro? [zloc]
  (and zloc (= (n/tag (z/node zloc)) :reader-macro)))

(defn- namespaced-map? [zloc]
  (and zloc (= (n/tag (z/node zloc)) :namespaced-map)))

(defn- missing-whitespace? [zloc]
  (and (element? zloc)
       (not (reader-macro? (z/up* zloc)))
       (not (namespaced-map? (z/up* zloc)))
       (element? (z/right* zloc))))

(defn insert-missing-whitespace [form]
  (transform form edit-all missing-whitespace? z/insert-space-right))

(defn- space? [zloc]
  (= (z/tag zloc) :whitespace))

(defn- line-comment? [zloc]
  (and (comment? zloc) (re-matches #"(?s);;([^;].*)?" (z/string zloc))))

(defn- comma? [zloc]
  (some-> zloc z/node n/comma?))

(defn- line-break? [zloc]
  (or (z/linebreak? zloc) (comment? zloc)))

(defn- skip-whitespace [zloc]
  (z/skip z/next* space? zloc))

(defn- skip-whitespace-and-commas
  ([zloc] (skip-whitespace-and-commas zloc z/next*))
  ([zloc f] (z/skip f (some-fn space? comma?) zloc)))

(defn- skip-clojure-whitespace
  ([zloc] (skip-clojure-whitespace zloc z/next*))
  ([zloc f] (z/skip f clojure-whitespace? zloc)))

(defn- count-newlines [zloc]
  (loop [zloc' zloc, newlines 0]
    (if (z/linebreak? zloc')
      (recur (-> zloc' z/right* skip-whitespace-and-commas)
             (-> zloc' z/string count (+ newlines)))
      (if (comment? (skip-clojure-whitespace zloc z/left*))
        (inc newlines)
        newlines))))

(defn- final-transform-element? [zloc]
  (nil? (skip-clojure-whitespace (z/next* zloc))))

(defn- consecutive-blank-line? [zloc]
  (and (> (count-newlines zloc) 2)
       (not (final-transform-element? zloc))))

(defn- remove-clojure-whitespace [zloc]
  (if (clojure-whitespace? zloc)
    (recur (z/remove* zloc))
    zloc))

(defn- replace-consecutive-blank-lines [zloc]
  (let [zloc-elem-before (-> zloc
                             skip-clojure-whitespace
                             z/prev*
                             remove-clojure-whitespace)]
    (-> zloc-elem-before
        z/next*
        (z/insert-left* (n/newlines (if (comment? zloc-elem-before) 1 2))))))

(defn remove-consecutive-blank-lines [form]
  (transform form edit-all consecutive-blank-line? replace-consecutive-blank-lines))

(defn- indentation? [zloc]
  (and (line-break? (z/left* zloc)) (space? zloc)))

(defn- comment-next? [zloc]
  (-> zloc z/next* skip-whitespace comment?))

(defn- comment-next-other-than-line-comment? [zloc]
  (when-let [znext (-> zloc z/next* skip-whitespace)]
    (and (comment? znext) (not (line-comment? znext)))))

(defn- should-indent? [zloc opts]
  (and (line-break? zloc)
       (if (:indent-line-comments? opts)
         (not (comment-next-other-than-line-comment? zloc))
         (not (comment-next? zloc)))))

(defn- should-unindent? [zloc opts]
  (and (indentation? zloc)
       (if (:indent-line-comments? opts)
         (not (comment-next-other-than-line-comment? zloc))
         (not (comment-next? zloc)))))

(defn unindent
  ([form]
   (unindent form {}))
  ([form opts]
   (transform form edit-all #(should-unindent? % opts) z/remove*)))

(def ^:private start-element
  {:meta "^", :meta* "#^", :vector "[",       :map "{"
   :list "(", :eval "#=",  :uneval "#_",      :fn "#("
   :set "#{", :deref "@",  :reader-macro "#", :unquote "~"
   :var "#'", :quote "'",  :syntax-quote "`", :unquote-splicing "~@"
   :namespaced-map "#"})

(defn- prior-line-string [zloc]
  (loop [zloc     zloc
         worklist '()]
    (if-let [p (z/left* zloc)]
      (let [s            (str (n/string (z/node p)))
            new-worklist (cons s worklist)]
        (if-not (includes? s "\n")
          (recur p new-worklist)
          (apply str new-worklist)))
      (if-let [p (z/up* zloc)]
        ;; newline cannot be introduced by start-element
        (recur p (cons (start-element (n/tag (z/node p))) worklist))
        (apply str worklist)))))

(defn- last-line-in-string ^String [^String s]
  (subs s (inc (.lastIndexOf s "\n"))))

(defn- margin [zloc]
  (-> zloc prior-line-string last-line-in-string count))

(defn- whitespace [width]
  (n/whitespace-node (apply str (repeat width " "))))

(defn- coll-indent [zloc]
  (-> zloc z/leftmost* margin))

(defn- uneval? [zloc]
  (= (z/tag zloc) :uneval))

(defn- index-of [zloc]
  (->> (iterate z/left zloc)
       (remove uneval?)
       (take-while identity)
       (count)
       (dec)))

(defn- meta? [zloc]
  (#{:meta :meta*} (z/tag zloc)))

(defn- skip-meta [zloc]
  (if (meta? zloc)
    (-> zloc z/down z/right recur)
    zloc))

(defn- cursive-two-space-list-indent? [zloc]
  (-> zloc z/leftmost* skip-meta z/tag #{:vector :map :list :set} not))

(defn- zprint-two-space-list-indent? [zloc]
  (-> zloc z/leftmost* z/tag #{:token :list}))

(defn two-space-list-indent? [zloc context]
  (case (:function-arguments-indentation context)
    :community false
    :cursive (cursive-two-space-list-indent? zloc)
    :zprint (zprint-two-space-list-indent? zloc)))

(defn- list-indent [zloc context]
  (if (> (index-of zloc) 1)
    (-> zloc z/leftmost* z/right margin)
    (cond-> (coll-indent zloc)
      (two-space-list-indent? zloc context) inc)))

(def indent-size 2)

(defn- indent-width [zloc]
  (case (z/tag zloc)
    :list indent-size
    :fn   (inc indent-size)))

(defn pattern? [v]
  (instance? #?(:clj Pattern :cljs js/RegExp) v))

#?(:clj
   (defn- top-level-form [zloc]
     (->> zloc
          (iterate z/up)
          (take-while (complement root?))
          last)))

(defn- token? [zloc]
  (= (z/tag zloc) :token))

(defn- ns-token? [zloc]
  (and (token? zloc)
       (= 'ns (z/sexpr zloc))))

(defn- ns-form? [zloc]
  (and (top? zloc)
       (= (z/tag zloc) :list)
       (some-> zloc z/down ns-token?)))

(defn- token-value [zloc]
  (let [zloc (skip-meta zloc)]
    (when (token? zloc) (z/sexpr zloc))))

(defn- reader-conditional? [zloc]
  (and (reader-macro? zloc) (#{"?" "?@"} (-> zloc z/down token-value str))))

(defn- find-next-keyword [zloc]
  (z/find zloc z/right #(n/keyword-node? (z/node %))))

(defn- first-symbol-in-reader-conditional [zloc]
  (when (reader-conditional? zloc)
    (when-let [key-loc (-> zloc z/down z/right z/down find-next-keyword)]
      (when-let [value-loc (-> key-loc z/next skip-meta)]
        (when (token? value-loc)
          (z/sexpr value-loc))))))

(defn- form-symbol [zloc]
  (let [zloc (z/leftmost zloc)
        sym  (or (token-value zloc)
                 (first-symbol-in-reader-conditional zloc))]
    (when (symbol? sym) sym)))

(defn- index-matches-top-argument? [zloc depth idx]
  (and (> depth 0)
       (= (inc idx) (index-of (nth (iterate z/up zloc) depth)))))

(defn- qualify-symbol-by-alias-map [possible-sym alias-map]
  (when-let [ns-str (namespace possible-sym)]
    (symbol (get alias-map ns-str ns-str) (name possible-sym))))

(defn- qualify-symbol-by-refer-map [possible-sym refer-map]
  (when-not (namespace possible-sym)
    (when-let [ns-str (get refer-map (str possible-sym))]
      (symbol ns-str (name possible-sym)))))

(defn- qualify-symbol-by-ns-name [sym ns-name]
  (when ns-name (symbol (name ns-name) (name sym))))

(defn- fully-qualified-symbol [sym context]
  (or (qualify-symbol-by-alias-map sym (:alias-map context))
      (qualify-symbol-by-refer-map sym (:refer-map context))
      (qualify-symbol-by-ns-name sym (:ns-name context))))

(defn- string-matches-key-part? [s key-part]
  (if (pattern? key-part) (re-find key-part s) (= s (name key-part))))

(defn- parts-match-vector-key? [sym-ns sym-name [ns-key name-key]]
  (and (string-matches-key-part? sym-ns ns-key)
       (string-matches-key-part? sym-name name-key)))

(defn- form-matches-key? [zloc key context]
  (when-some [sym (form-symbol zloc)]
    (let [full-sym (fully-qualified-symbol sym context)
          sym-name (name sym)
          sym-ns   (or (some-> full-sym namespace) (namespace sym))]
      (cond
        (vector? key)           (parts-match-vector-key? sym-ns sym-name key)
        (pattern? key)          (re-find key sym-name)
        (qualified-symbol? key) (= key full-sym)
        (symbol? key)           (= (name key) sym-name)))))

(defn- inner-indent [zloc key depth idx context]
  (let [top (nth (iterate z/up zloc) depth)]
    (when (and (z/left zloc)
               (form-matches-key? top key context)
               (or (nil? idx) (index-matches-top-argument? zloc depth idx)))
      (let [zup (z/up zloc)]
        (+ (margin zup) (indent-width zup))))))

(defn- nth-form [zloc n]
  (reduce (fn [z f] (when z (f z)))
          (z/leftmost zloc)
          (repeat n z/right)))

(defn- first-form-in-line? [zloc]
  (and (some? zloc)
       (if-let [zloc (z/left* zloc)]
         (if (space? zloc)
           (recur zloc)
           (or (z/linebreak? zloc) (comment? zloc)))
         true)))

(defn- block-indent [zloc key idx context]
  (when (form-matches-key? zloc key context)
    (let [zloc-after-idx (some-> zloc (nth-form (inc idx)))]
      (if (and (or (nil? zloc-after-idx) (first-form-in-line? zloc-after-idx))
               (> (index-of zloc) idx))
        (inner-indent zloc key 0 nil context)
        (list-indent zloc context)))))

(def default-indents
  (merge (read-resource "cljfmt/indents/clojure.clj")
         (read-resource "cljfmt/indents/compojure.clj")
         (read-resource "cljfmt/indents/fuzzy.clj")))

(def default-aligned-forms
  (read-resource "cljfmt/aligned_forms/clojure.clj"))

(def blank-line-forms
  (read-resource "cljfmt/blank_line_forms/clojure.clj"))

(def default-options
  {:alias-map                               {}
   :align-binding-columns?                  false
   :align-map-columns?                      false
   :align-single-column-lines?              false
   :aligned-forms                           default-aligned-forms
   :max-column-alignment-gap                nil
   :max-column-alignment-width              nil
   :blank-line-forms                        blank-line-forms
   :blank-lines-separate-alignment?         false
   :comment-annotations                     ["TODO" "FIXME" "OPTIMIZE" "HACK" "REVIEW"]
   :extra-aligned-forms                     {}
   :extra-blank-line-forms                  {}
   :extra-indents                           {}
   :function-arguments-indentation          :community
   :indent-line-comments?                   false
   :indentation?                            true
   :indents                                 default-indents
   :normalize-newlines-at-file-end?         false
   :insert-missing-whitespace?              true
   :max-line-length                         80
   :reflow-comments?                        false
   :remove-blank-lines-in-forms?            false
   :remove-consecutive-blank-lines?         true
   :remove-multiple-non-indenting-spaces?   false
   :remove-surrounding-whitespace?          true
   :remove-trailing-whitespace?             true
   :sort-ns-references?                     false
   :split-keypairs-over-multiple-lines?     false
   :split-keypairs-only-in-multiline-forms? false})

(defmulti ^:private indenter-fn
  (fn [_sym _context [type & _args]] type))

(defmethod indenter-fn :inner [sym context [_ depth idx]]
  (fn [zloc] (inner-indent zloc sym depth idx context)))

(defmethod indenter-fn :block [sym context [_ idx]]
  (fn [zloc] (block-indent zloc sym idx context)))

(defmethod indenter-fn :default [sym context [_]]
  (fn [zloc]
    (when (form-matches-key? zloc sym context)
      (list-indent zloc context))))

(defn- make-indenter [[key opts] context]
  (apply some-fn (map (partial indenter-fn key context) opts)))

(defn- indent-order [[key specs]]
  (let [get-depth (fn [[type depth]] (if (= type :inner) depth 0))
        max-depth (transduce (map get-depth) max 0 specs)
        key-order  (cond
                     (qualified-symbol? key) 0
                     (simple-symbol? key)    1
                     (pattern? key)          2)]
    [(- max-depth) key-order (str key)]))

(defn- custom-indent [zloc indenter context]
  (or (when indenter (indenter zloc))
      (list-indent zloc context)))

(defn- indent-amount [zloc indenter context]
  (let [tag (-> zloc z/up z/tag)
        gp  (-> zloc z/up z/up)]
    (cond
      (reader-conditional? gp) (coll-indent zloc)
      (#{:list :fn} tag)       (custom-indent zloc indenter context)
      (= :meta tag)            (indent-amount (z/up zloc) indenter context)
      :else                    (coll-indent zloc))))

(defn- indent-line [zloc indenter context]
  (let [width (indent-amount zloc indenter context)]
    (if (> width 0)
      (z/insert-right* zloc (whitespace width))
      zloc)))

(defn- find-namespace [zloc]
  (some-> zloc root z/down (z/find z/right ns-form?) z/down z/next z/sexpr))

(defn indent
  ([form]
   (indent form default-indents default-options))
  ([form indents]
   (indent form indents default-options))
  ([form indents opts]
   (let [ns-name (or (::ns-name opts) (find-namespace (z/of-node form)))
         sorted-indents (sort-by indent-order indents)
         context (merge (select-keys opts [:function-arguments-indentation
                                           :alias-map :refer-map])
                        {:ns-name ns-name})
         indenter (some->> (seq sorted-indents)
                           (map #(make-indenter % context))
                           (apply some-fn))]
     (transform form edit-all #(should-indent? % opts)
                #(indent-line % indenter context)))))

(defn- preceded-by-line-break? [zloc]
  (loop [previous (z/left* zloc)]
    (cond
      (line-break? previous)
      true
      (z/whitespace-or-comment? previous)
      (recur (z/left* previous)))))

(defn- insert-newline-left [zloc]
  (z/insert-left* zloc (n/newlines 1)))

(defn- multiline? [zloc]
  (includes? (z/string zloc) "\n"))

(defn- multiline-map? [zloc]
  (and (z/map? zloc) (multiline? zloc)))

(defn- split-map-keypairs [zloc]
  (if-some [child (z/down* zloc)]
    (loop [child child, key? true]
      (let [sexpr? (z/sexpr-able? child)
            child  (cond-> child
                     (and sexpr? key? (z/left child)
                          (not (preceded-by-line-break? child)))
                     insert-newline-left)]
        (if-some [right (z/right* child)]
          (recur right (cond-> key? sexpr? not))
          (z/up child))))
    zloc))

(defn split-keypairs-over-multiple-lines [form]
  (transform form edit-all z/map? split-map-keypairs))

(defn split-keypairs-only-in-multiline-forms [form]
  (transform form edit-all multiline-map? split-map-keypairs))

(defn reindent
  ([form]
   (indent (unindent form)))
  ([form indents]
   (indent (unindent form) indents))
  ([form indents opts]
   (indent (unindent form opts) indents opts)))

(defn final? [zloc]
  (and (nil? (z/right* zloc)) (root? (z/up* zloc))))

(defn- trailing-whitespace? [zloc]
  (and (space? zloc)
       (or (z/linebreak? (z/right* zloc)) (final? zloc))))

(defn remove-trailing-whitespace [form]
  (transform form edit-all trailing-whitespace? z/remove*))

(defn normalize-newlines-at-file-end [s]
  (cond-> (str/trimr s)
    (not (str/blank? s)) (str "\n")))

(defn- replace-with-one-space [zloc]
  (z/replace* zloc (whitespace 1)))

(defn- non-indenting-whitespace? [zloc]
  (and (space? zloc)
       (not (indentation? zloc))
       (not (comment? (z/right* zloc)))))

(defn remove-multiple-non-indenting-spaces [form]
  (transform form edit-all non-indenting-whitespace? replace-with-one-space))

(def ^:private ns-reference-symbols
  #{:import :require :require-macros :use})

(defn- ns-reference? [zloc]
  (and (z/list? zloc)
       (some-> zloc z/up ns-form?)
       (-> zloc z/sexpr first ns-reference-symbols)))

(defn- re-indexes [re s]
  (let [matcher    #?(:clj  (re-matcher re s)
                      :cljs (js/RegExp. (.-source re) "g"))
        next-match #?(:clj  #(when (.find matcher)
                               [(.start matcher) (.end matcher)])
                      :cljs #(when-let [result (.exec matcher s)]
                               [(.-index result) (.-lastIndex matcher)]))]
    (take-while some? (repeatedly next-match))))

(defn- re-seq-matcher [re charmap coll]
  {:pre (every? charmap coll)}
  (let [s (apply str (map charmap coll))
        v (vec coll)]
    (for [[start end] (re-indexes re s)]
      {:value (subvec v start end)
       :start start
       :end   end})))

(defn- find-elements-with-comments [nodes]
  (re-seq-matcher #"(CNS*)*E(S*C)?"
                  #(case (n/tag %)
                     (:whitespace :comma) \S
                     :comment \C
                     :newline \N
                     \E)
                  nodes))

(defn- splice-into [coll splices]
  (letfn [(splice [v i splices]
            (when-let [[{:keys [value start end]} & splices] (seq splices)]
              (lazy-cat (subvec v i start) value (splice v end splices))))]
    (splice (vec coll) 0 splices)))

(defn- add-newlines-after-comments [nodes]
  (mapcat #(if (n/comment? %) [% (n/newlines 1)] [%]) nodes))

(defn- remove-newlines-after-comments [nodes]
  (mapcat #(when-not (and %1 (n/comment? %1) (n/linebreak? %2)) [%2])
          (cons nil nodes)
          nodes))

(defn- sort-node-arguments-by [f nodes]
  (let [nodes  (add-newlines-after-comments nodes)
        args   (rest (find-elements-with-comments nodes))
        sorted (sort-by f (map :value args))]
    (->> sorted
         (map #(assoc %1 :value %2) args)
         (splice-into nodes)
         (remove-newlines-after-comments))))

(defn- update-children [zloc f]
  (let [node (z/node zloc)]
    (z/replace zloc (n/replace-children node (f (n/children node))))))

(defn- nodes-string [nodes]
  (apply str (map n/string nodes)))

(defn- remove-node-metadata [nodes]
  (mapcat #(if (= (n/tag %) :meta)
             (rest (n/children %))
             [%])
          nodes))

(defn- node-sort-string [nodes]
  (-> (remove (some-fn n/comment? n/whitespace?) nodes)
      (remove-node-metadata)
      (nodes-string)
      (str/replace #"[\[\]\(\)\{\}]" "")
      (str/trim)
      (str/lower-case)))

(defn sort-arguments [zloc]
  (update-children zloc #(sort-node-arguments-by node-sort-string %)))

(defn sort-ns-references [form]
  (transform form edit-all ns-reference? sort-arguments))

(defn- reduce-columns [zloc f init]
  (loop [zloc zloc, col 0, acc init]
    (if-some [zloc (skip-whitespace-and-commas zloc z/right*)]
      (if (line-break? zloc)
        (recur (z/right* zloc) 0 acc)
        (recur (z/right* zloc) (inc col) (f zloc col acc)))
      acc)))

(defn- count-columns [zloc]
  (inc (reduce-columns zloc #(max %2 %3) 0)))

(defn- trailing-commas [zloc]
  (let [right (z/right* zloc)]
    (if (and right (comma? right))
      (-> right z/node n/string)
      "")))

(defn- node-end-position [zloc]
  (let [lines (str (prior-line-string zloc)
                   (n/string (z/node zloc))
                   (trailing-commas zloc))]
    (transduce (comp (remove #(str/starts-with? % ";"))
                     (map count))
               max 0 (str/split lines #"\r?\n"))))

(defn- single-column-line? [zloc]
  (and (let [right (skip-whitespace-and-commas (z/right* zloc) z/right*)]
         (or (nil? right) (line-break? right)))
       (let [left (skip-whitespace-and-commas (z/left* zloc) z/left*)]
         (or (nil? left) (line-break? left)))))

(defn- node-str-length [zloc]
  (-> zloc z/node n/string count))

(defn- update-space-left [zloc delta]
  (let [left (z/left* zloc)]
    (cond
      (space? left) (let [n (max 0 (+ delta (node-str-length left)))]
                      (z/right* (z/replace* left (n/spaces n))))
      (pos? delta)  (z/insert-space-left zloc delta)
      :else         zloc)))

(defn- nil-if-end [zloc]
  (when (and zloc (not (z/end? zloc))) zloc))

(defn- skip-to-next-line [zloc]
  (->> zloc (z/skip z/next* (complement line-break?)) z/next nil-if-end))

(defn- pad-inside-node [zloc padding]
  (if-some [zloc (z/down zloc)]
    (loop [zloc zloc]
      (if-some [zloc (skip-to-next-line zloc)]
        (recur (update-space-left zloc padding))
        zloc))
    zloc))

(defn- pad-node [zloc padding]
  (-> (update-space-left zloc padding)
      (z/subedit-> (pad-inside-node padding))))

(defn- count-spaces [zloc]
  (if (space? zloc) (node-str-length zloc) 0))

(defn- pad-to-position
  [zloc start-position {max-gap     :max-column-alignment-gap
                        align-width :max-column-alignment-width}]
  {:pre [(or (nil? max-gap) (pos-int? max-gap))
         (or (nil? align-width) (pos-int? align-width))]}
  (let [old-gap (count-spaces (z/left* zloc))
        delta   (- start-position (margin zloc))
        new-gap (+ old-gap delta)]
    (if (or (< new-gap 1)
            (and max-gap (> new-gap max-gap)))
      (pad-node zloc (- 1 old-gap))
      (pad-node zloc delta))))

(defn- edit-column [zloc column f]
  (loop [zloc zloc, col 0]
    (if-some [zloc (skip-whitespace-and-commas zloc z/right*)]
      (let [zloc (if (and (= col column) (not (line-break? zloc)))
                   (f zloc)
                   zloc)
            col  (if (line-break? zloc) 0 (inc col))]
        (if-some [zloc (z/right* zloc)]
          (recur zloc col)
          zloc))
      zloc)))

(defn- end-of-column-group? [zloc]
  (line-break? zloc) (> (count-newlines zloc) 1))

(defn- find-start-of-column-group [zloc]
  (z/skip z/left* #(some-> % z/left* end-of-column-group? not) zloc))

(defn- reduce-column-group [zloc f init]
  (loop [zloc (find-start-of-column-group zloc)
         col 0, acc init]
    (let [zloc (skip-whitespace-and-commas zloc z/right*)]
      (if (or (nil? zloc) (end-of-column-group? zloc))
        acc
        (if (line-break? zloc)
          (recur (z/right* zloc) 0 acc)
          (recur (z/right* zloc) (inc col) (f zloc col acc)))))))

(defn- column-start-position
  [zloc col {align-width    :max-column-alignment-width
             align-singles? :align-single-column-lines?
             separate?      :blank-lines-separate-alignment?}]
  (let [reduce-fn (if separate?
                    reduce-column-group
                    reduce-columns)
        collector (fn [zloc c positions]
                    (if (and (= c (dec col))
                             (or align-singles?
                                 (not (single-column-line? zloc))))
                      (conj positions (node-end-position zloc))
                      positions))
        positions (reduce-fn zloc collector [])
        threshold (when align-width (+ (apply min 0 positions) align-width))]
    (inc (apply max 0 (if threshold
                        (filter #(<= % threshold) positions)
                        positions)))))

(defn- align-one-column
  [zloc col {:keys [blank-lines-separate-alignment?] :as opts}]
  (if-some [zloc (z/down zloc)]
    (let [start-position-fn (if blank-lines-separate-alignment?
                              #(column-start-position % col opts)
                              (constantly
                               (column-start-position zloc col opts)))
          edit-column-fn    #(pad-to-position % (start-position-fn %) opts)]
      (z/up (edit-column zloc col edit-column-fn)))
    zloc))

(defn- align-columns [zloc opts]
  (reduce #(align-one-column %1 %2 opts)
          zloc
          (-> zloc z/down count-columns range rest)))

(defn align-map-columns
  ([form]
   (align-map-columns form default-options))
  ([form opts]
   (transform form edit-all z/map? #(align-columns % opts))))

(defn- matching-form-index? [zloc [k indexes] context]
  (if (= :all indexes)
    (and (or (z/list? zloc)
             (= (z/tag zloc) :fn))
         (form-matches-key? (z/down zloc) k context))
    (and (z/list? (z/up zloc))
         (form-matches-key? zloc k context)
         (contains? (set indexes) (dec (index-of zloc))))))

(defn- matching-form? [zloc form-indexes context]
  (and (or (z/list? zloc)
           (= (z/tag zloc) :fn)
           (z/list? (z/up zloc)))
       (some #(matching-form-index? zloc % context) form-indexes)))

(defn align-form-columns [form aligned-forms opts]
  (let [ns-name  (or (::ns-name opts) (find-namespace (z/of-node form)))
        context  {:alias-map (:alias-map opts)
                  :refer-map (:refer-map opts)
                  :ns-name ns-name}
        aligned? #(matching-form? % aligned-forms context)]
    (transform form edit-all aligned? #(align-columns % opts))))

(defn realign-form
  "Realign a rewrite-clj form such that the columns line up into columns."
  ([form]
   (realign-form form default-options))
  ([form opts]
   (-> form z/of-node (align-columns opts) z/root)))

(defn- unalign-from-space [zloc]
  (pad-node (z/right* zloc) (- 1 (node-str-length zloc))))

(defn unalign-form
  "Remove any consecutive non-indenting whitespace within the form."
  [form]
  (-> form z/of-node z/down
      (edit-all non-indenting-whitespace? unalign-from-space z/right*)
      z/root))

(defn- blank-line-in-form? [zloc blank-line-forms context]
  (and (z/linebreak? zloc)
       (> (count-newlines zloc) 1)
       (not (z/map? (z/up zloc)))
       (not (root? (z/up zloc)))
       (not (matching-form? (z/up zloc) blank-line-forms context))))

(defn- replace-with-single-newline [zloc]
  (z/replace zloc (n/newline-node "\n")))

(defn remove-blank-lines-in-forms [form blank-line-forms opts]
  (let [ns-name     (or (::ns-name opts) (find-namespace (z/of-node form)))
        context     {:alias-map (:alias-map opts)
                     :refer-map (:refer-map opts)
                     :ns-name ns-name}
        blank-line? #(blank-line-in-form? % blank-line-forms context)]
    (transform form edit-all blank-line? replace-with-single-newline)))

(defn- left-skipping-space [zloc]
  (let [zloc (z/left* zloc)]
    (cond-> zloc (space? zloc) z/left*)))

(defn- whole-line-comment? [zloc]
  (and (comment? zloc)
       (if-let [left (left-skipping-space zloc)]
         (line-break? left)
         (root? (z/up* zloc)))))

(defn- annotation-pattern [annotations]
  (when (seq annotations)
    (str "(?:"
         (str/join "|" (map #(str/replace % #"\W" (fn [c] (str "\\" c)))
                            annotations))
         "):")))

(defn- annotation-spacing-pattern [annotations]
  (when-let [annotation (annotation-pattern annotations)]
    (re-pattern (str "^(;+ +" annotation ")(?=\\S)"))))

(defn- space-comment [comment annotation-spacing]
  (cond-> (str/replace comment #"^(;+)(?=[^;\s])" "$1 ")
    annotation-spacing (str/replace annotation-spacing "$1 ")))

(defn- comment-line-pattern [annotations]
  (let [annotation (annotation-pattern annotations)
        list-item  "(?:[-*+]|\\d+[.)])"
        markers    (str/join "|" (remove nil? [list-item annotation]))]
    (re-pattern (str "^(;+)( +)"
                     ;; headings, block quotes, table rows and rules; markers on
                     ;; their own, which would start a list item or an
                     ;; annotation if text was joined to them; and markers
                     ;; followed by a tab, as text that follows a tab is left
                     ;; as it is
                     "(?!#{1,6}(?:\\s|$)|[>|]|[-=*_]{3,}\\s*$"
                     "|(?:" markers ") *(?:[^\\S ]|$))"
                     "(" list-item " +"
                     ;; the space after an annotation is optional so that a
                     ;; word such as TODO:x is not wrapped to the start of a
                     ;; line, where it would be given a space
                     (when annotation (str "|" annotation " *"))
                     ")?(?=\\S)"))))

(defn- fence-delimiter [line]
  ;; backticks later in the line make it inline code
  (second (re-find #"^;+ *(`{3,}(?=[^`]*$)|~{3,})" line)))

(defn- closes-fence? [line delimiter]
  (some-> (re-find #"^;+ *(`{3,}|~{3,})\s*$" line)
          second
          (str/starts-with? delimiter)))

(defn- parse-comment-line [line pattern]
  (when-not (fence-delimiter line)
    (when-let [[_ semicolons spaces marker] (re-find pattern line)]
      {:semicolons semicolons
       :indent     (count spaces)
       ;; an annotation is given the space that it may lack after its colon
       :marker     (some-> marker (str/replace #":$" ": "))})))

(defn- parse-comment-lines [lines pattern]
  (first
   (reduce (fn [[lines fence] {:keys [text] :as line}]
             (if fence
               [(conj lines line) (when-not (closes-fence? text fence) fence)]
               (let [parsed (parse-comment-line text pattern)]
                 [(conj lines (assoc line :parsed parsed))
                  (when-not parsed (fence-delimiter text))])))
           [[] nil]
           lines)))

(defn- comment-words [text]
  ;; one token is matched at a time, as repeating a group of alternatives
  ;; overflows the stack on a long word
  (->> (re-seq #"(`+)(?!`).*?[^`]\1(?!`)|`+|[^\s`]+|\s+" text)
       (mapcat (fn [[token inline-code]]
                 (cond
                   ;; runs of spaces are part of a word in inline code, where
                   ;; they are kept
                   inline-code            (re-seq #" {2,}|[^ ]+| " token)
                   (re-find #"^\s" token) [" "]
                   :else                  [token])))
       (partition-by #{" "})
       (remove (comp #{" "} first))
       (map str/join)))

(defn- reflow-words [words width start? break?]
  (let [units (reduce (fn [units word]
                        (if (or (empty? units)
                                (and (break? word)
                                     (or (next units) (start? (first units)))))
                          (conj units [word])
                          (conj (pop units) (conj (peek units) word))))
                      []
                      words)]
    (->> (map #(str/join " " %) units)
         (reduce (fn [[lines length] unit]
                   (let [length (+ length 1 (count unit))]
                     (if (and (seq lines) (<= length width))
                       [(conj (pop lines) (conj (peek lines) unit)) length]
                       [(conj lines [unit]) (count unit)])))
                 [[] 0])
         first
         (map #(str/join " " %)))))

(defn- continues-comment-paragraph? [{:keys [semicolons indent marker]}]
  (let [hanging (+ indent (count marker))
        ;; the other lines of an annotation may not be indented yet
        indents (cond-> #{hanging} (re-find #": *$" (str marker)) (conj indent))]
    (fn [{line :parsed}]
      (and line
           (= semicolons (:semicolons line))
           (not (:marker line))
           (contains? indents (:indent line))))))

(defn- reflow-comment-paragraph
  [[{:keys [margin text parsed]} & lines] continues? pattern max-line-length]
  (let [{:keys [semicolons indent marker]} parsed
        spaces  #(apply str (repeat % " "))
        prefix  (str semicolons (spaces indent) marker)
        hanging (str semicolons (spaces (+ indent (count marker))))
        ;; the lines have to be read in the same way when they are reflowed
        ;; again, so the first can't end before the words that make it start
        ;; the paragraph
        start?  #(= parsed (parse-comment-line (str prefix (str/join " " %))
                                               pattern))
        ;; and the others can't start with a word that wouldn't continue the
        ;; paragraph on its own
        break?  #(continues?
                  {:parsed (parse-comment-line (str hanging %) pattern)})
        words   (->> (map #(str/replace (:text %) #"^;+" "") lines)
                     (cons (str/replace text pattern ""))
                     (map str/trim)
                     (str/join " ")
                     comment-words)
        width   (- max-line-length (count margin) (count prefix))]
    (map (fn [prefix line] {:margin margin, :text (str prefix line)})
         (cons prefix (repeat hanging))
         (reflow-words words width start? break?))))

(defn- reflow-parsed-comment-lines [lines pattern max-line-length]
  (loop [[{:keys [parsed] :as line} & lines] lines
         columns #{1}
         result  []]
    (let [{:keys [indent marker]} parsed
          columns (if parsed (set (filter #(<= % indent) columns)) columns)
          start?  (and parsed
                       (if marker
                         (< indent (+ 4 (apply max columns)))
                         (contains? columns indent)))]
      (cond
        (nil? line)
        result

        start?
        (let [continues?     (continues-comment-paragraph? parsed)
              [others lines] (split-with continues? lines)]
          (recur lines
                 (cond-> columns marker (conj (+ indent (count marker))))
                 (into result (reflow-comment-paragraph
                               (cons line others) continues? pattern
                               max-line-length))))

        :else
        (recur lines columns (conj result line))))))

(defn- reflow-comment-lines [lines pattern max-line-length]
  ;; lines with another number of semicolons are a comment of their own, which
  ;; the indentation of a list is not carried over to
  (->> (parse-comment-lines lines pattern)
       (partition-by #(re-find #"^;+" (:text %)))
       (mapcat #(reflow-parsed-comment-lines % pattern max-line-length))))

(defn- comment-run [zloc]
  (loop [run [zloc]]
    (let [right (z/right* (peek run))]
      (cond
        (comment? right)
        (recur (conj run right))

        (and (space? right) (comment? (z/right* right)))
        (recur (conj run right (z/right* right)))

        :else
        run))))

(defn- replace-comment-run [zloc run [node & nodes]]
  ;; z/remove* moves back to the leaf at zloc
  (let [zloc (nth (iterate #(-> % z/right* z/remove*) zloc) (dec (count run)))]
    (reduce #(-> %1 (z/insert-right* %2) z/right*)
            (z/replace* zloc node)
            nodes)))

(defn- reflow-comment-block [zloc pattern max-line-length]
  (let [run      (comment-run zloc)
        string   (apply str (map z/string run))
        margin   (apply str (repeat (margin zloc) " "))
        lines    (for [line (str/split-lines (str margin string))
                       :let [text (str/triml line)]]
                   {:margin (subs line 0 (- (count line) (count text)))
                    :text   text})
        reflowed (-> (->> (reflow-comment-lines lines pattern max-line-length)
                          (map #(str (:margin %) (:text %)))
                          (str/join "\n"))
                     (subs (count margin))
                     (cond-> (str/ends-with? string "\n") (str "\n")))]
    (if (= string reflowed)
      zloc
      (replace-comment-run zloc run (n/children (p/parse-string-all reflowed))))))

(defn reflow-comments
  ([form]
   (reflow-comments form default-options))
  ([form {:keys [comment-annotations max-line-length]}]
   (let [spacing (annotation-spacing-pattern comment-annotations)
         pattern (comment-line-pattern comment-annotations)
         ;; the annotations of whole-line comments are spaced when they are
         ;; reflowed, as those in Markdown code blocks are left as they are
         space   #(space-comment (z/string %)
                                 (when-not (whole-line-comment? %) spacing))]
     (-> (z/of-node form)
         root
         (edit-all #(and (comment? %) (not= (z/string %) (space %)))
                   #(z/replace* % (n/comment-node (subs (space %) 1))))
         root
         (edit-all #(and (whole-line-comment? %)
                         (str/starts-with? (z/string %) ";;;")
                         (space? (z/left* %)))
                   #(-> % z/left* z/remove* z/next*))
         root
         (edit-all #(and (whole-line-comment? %)
                         (not (whole-line-comment? (left-skipping-space %))))
                   #(reflow-comment-block % pattern max-line-length))
         z/root))))

#?(:clj
   (defn- ns-require-form? [zloc]
     (and (some-> zloc top-level-form ns-form?)
          (some-> zloc z/child-sexprs first (= :require)))))

#?(:clj
   (defn- as-keyword? [zloc]
     (and (= :token (z/tag zloc))
          (= :as (z/sexpr zloc)))))

#?(:clj
   (defn- refer-keyword? [zloc]
     (and (= :token (z/tag zloc))
          (= :refer (z/sexpr zloc)))))

#?(:clj
   (defn- symbol-node? [zloc]
     (some-> zloc z/node n/symbol-node?)))

#?(:clj
   (defn- leftmost-symbol [zloc]
     (some-> zloc z/leftmost (z/find (comp symbol-node? skip-meta)))))

#?(:clj (defn- ns-require-form-parent [grandparent-node]
          (when-not (ns-require-form? grandparent-node)
            (when (or (z/vector? grandparent-node)
                      (z/list? grandparent-node))
              (some-> (z/find (-> grandparent-node z/down skip-meta)
                              (comp skip-meta z/right)
                              symbol-node?)
                      z/sexpr)))))

#?(:clj (defn- join-ns-str [parent-namespace current-ns]
          (if parent-namespace
            (format "%s.%s" parent-namespace current-ns)
            (str current-ns))))

#?(:clj
   (defn- refer-zloc->refer-mapping [refer-zloc]
     (let [refers           (some-> refer-zloc
                                    (z/find-next (comp skip-meta z/right)
                                                 (some-fn z/vector? z/list?))
                                    z/sexpr)
           current-ns       (some-> refer-zloc leftmost-symbol z/sexpr)
           grandparent-node (some-> refer-zloc
                                    (z/find-next z/up (complement meta?))
                                    (z/find-next z/up (complement meta?)))
           parent-ns        (ns-require-form-parent grandparent-node)]
       (when (and (sequential? refers) (symbol? current-ns))
         (let [ns-str (join-ns-str parent-ns current-ns)]
           (->> refers (map (fn [sym] [(str sym) ns-str])) (into {})))))))

#?(:clj (defn- refer-map-for-form [form]
          (when-let [req-zloc (-> form z/of-node (z/find z/next ns-require-form?))]
            (->> (find-all req-zloc refer-keyword?)
                 (map refer-zloc->refer-mapping)
                 (apply merge)))))

#?(:clj
   (defn- as-zloc->alias-mapping [as-zloc]
     (let [alias            (some-> as-zloc
                                    (z/find-next (comp skip-meta z/right)
                                                 symbol-node?)
                                    z/sexpr)
           current-ns       (some-> as-zloc leftmost-symbol z/sexpr)
           grandparent-node (some-> as-zloc
                                    (z/find-next z/up (complement meta?))
                                    (z/find-next z/up (complement meta?)))
           parent-ns        (ns-require-form-parent grandparent-node)]
       (when (and (symbol? alias) (symbol? current-ns))
         {(str alias) (join-ns-str parent-ns current-ns)}))))

#?(:clj
   (defn- alias-map-for-form [form]
     (when-let [req-zloc (-> form z/of-node (z/find z/next ns-require-form?))]
       (->> (find-all req-zloc as-keyword?)
            (map as-zloc->alias-mapping)
            (apply merge)))))

(defn- stringify-map [m]
  (into {} (map (fn [[k v]] [(str k) (str v)])) m))

(defn reformat-form
  "Reformats a rewrite-clj form data structure. Accepts a map of
  [formatting options][1]. See also: [[reformat-string]].

  [1]: https://github.com/weavejester/cljfmt#formatting-options"
  ([form]
   (reformat-form form {}))
  ([form options]
   (let [opts      (merge default-options options)
         indents   (merge (:indents opts) (:extra-indents opts))
         aligned   (merge (:aligned-forms opts) (:extra-aligned-forms opts))
         blank     (merge (:blank-line-forms opts)
                          (:extra-blank-line-forms opts))
         alias-map #?(:clj  (merge (alias-map-for-form form)
                                   (stringify-map (:alias-map opts)))
                      :cljs (stringify-map (:alias-map opts)))
         refer-map #?(:clj  (merge (refer-map-for-form form)
                                   (stringify-map (:refer-map opts)))
                      :cljs (stringify-map (:refer-map opts)))
         ns-name   (find-namespace (z/of-node form))
         opts      (assoc opts :refer-map refer-map :alias-map alias-map
                          ::ns-name ns-name)]
     (-> form
         (cond-> (:sort-ns-references? opts)
           sort-ns-references)
         (cond-> (:split-keypairs-over-multiple-lines? opts)
           split-keypairs-over-multiple-lines)
         (cond-> (:split-keypairs-only-in-multiline-forms? opts)
           split-keypairs-only-in-multiline-forms)
         (cond-> (:remove-consecutive-blank-lines? opts)
           remove-consecutive-blank-lines)
         (cond-> (:remove-surrounding-whitespace? opts)
           remove-surrounding-whitespace)
         (cond-> (:insert-missing-whitespace? opts)
           insert-missing-whitespace)
         (cond-> (:remove-multiple-non-indenting-spaces? opts)
           remove-multiple-non-indenting-spaces)
         (cond-> (:indentation? opts)
           (reindent indents opts))
         (cond-> (:align-map-columns? opts)
           (align-map-columns opts))
         (cond-> (:align-form-columns? opts)
           (align-form-columns aligned opts))
         (cond-> (:remove-trailing-whitespace? opts)
           remove-trailing-whitespace)
         (cond-> (:remove-blank-lines-in-forms? opts)
           (remove-blank-lines-in-forms blank opts))
         (cond-> (:reflow-comments? opts)
           (reflow-comments opts))))))

(defn reformat-string
  "Reformat a string. Accepts a map of [formatting options][1].

  [1]: https://github.com/weavejester/cljfmt#formatting-options"
  ([form-string]
   (reformat-string form-string {}))
  ([form-string options]
   (-> (p/parse-string-all form-string)
       (reformat-form options)
       n/string
       (cond-> (:normalize-newlines-at-file-end? options)
         normalize-newlines-at-file-end))))

(def default-line-separator
  #?(:clj (System/lineSeparator) :cljs \newline))

(defn normalize-newlines [s]
  (str/replace s #"\r\n" "\n"))

(defn replace-newlines [s sep]
  (str/replace s #"\n" sep))

(defn find-line-separator [s]
  (or (re-find #"\r?\n" s) default-line-separator))

(defn wrap-normalize-newlines [f]
  (fn [s]
    (let [sep (find-line-separator s)]
      (-> s normalize-newlines f (replace-newlines sep)))))
