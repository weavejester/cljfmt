# Splitting keypairs

Two options put one keypair per line. They differ only in which hashmaps they
apply to:

| Option | Applies to |
| --- | --- |
| `:split-keypairs-over-multiple-lines?` | every hashmap |
| `:split-keypairs-only-in-multiline-forms?` | hashmaps that span more than one line |

Both default to false, which leaves hashmaps alone.

## A hashmap on a single line

Only `:split-keypairs-over-multiple-lines?` expands it.

```clojure
;; Input
{:a 1 :b 2}

;; :split-keypairs-over-multiple-lines?
{:a 1
 :b 2}

;; :split-keypairs-only-in-multiline-forms?
{:a 1 :b 2}
```

Note that the hashmap itself has to span the lines. A single-line hashmap
inside a form that spans lines is left alone:

```clojure
;; Input, and the result under either option
(defn f
  [{:keys [a b]}])
```

## A hashmap that spans more than one line

Both options split it, including the pairs that share a line.

```clojure
;; Input
{:a 22222222222222 :b 2
 :c 3              :d 4}

;; Either option
{:a 22222222222222
 :b 2
 :c 3
 :d 4}
```

A value that spans lines keeps its own layout, and the remaining pairs are put
on their own lines. It makes no difference how those pairs were arranged:

```clojure
;; Input
{:a [1
     2] :b 2 :c 3 :d 4}

;; Either option
{:a [1
     2]
 :b 2
 :c 3
 :d 4}
```

A pair that is already split stays split, because the rule only inserts
newlines. A comment between a key and its value counts the same way:

```clojure
;; Input
{:a ;; note
 1 :b 2}

;; Either option
{:a ;; note
 1
 :b 2}
```
