(ns isaac.provider.claude-code.claude-cli-private-launch-spec
  "What a process listing can show of a real child: its argv and its environment (isaac-9sve)."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [isaac.provider.claude-code.api.claude-cli :as sut]
    [speclj.core :refer [after before describe it should should= should-contain should-not-contain with]]))

(def ^:private token "canary-oauth-token")
(def ^:private soul "Canary soul.\nSecond line, with 'quotes' and $HOME.")

(def ^:private script
  "Records its argv and environment, then what it was handed privately."
  "#!/bin/sh
printf '%s\\n' \"$@\" > \"$REPORT/argv\"
env > \"$REPORT/env\"
[ -n \"$CLAUDE_CODE_OAUTH_TOKEN_FILE_DESCRIPTOR\" ] && cat <&3 > \"$REPORT/token\"
while [ $# -gt 0 ]; do
  if [ \"$1\" = --system-prompt-file ]; then
    printf '%s' \"$2\" > \"$REPORT/prompt-path\"
    ls -l \"$2\" > \"$REPORT/prompt-mode\"
    cat \"$2\" > \"$REPORT/prompt\"
  fi
  shift
done
cat > \"$REPORT/stdin\"
ls -A \"$(dirname \"$(cat \"$REPORT/prompt-path\")\")\" > \"$REPORT/private-dir\"
echo '{\"type\":\"result\",\"result\":\"aye\"}'
exit ${EXIT_CODE:-0}
")

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory
             "claude-launch" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- report [dir name]
  (let [file (io/file dir name)]
    (when (.exists file) (slurp file))))

(defn- await-gone? [path]
  (loop [n 0]
    (cond (not (.exists (io/file path))) true
          (< n 200) (do (Thread/sleep 10) (recur (inc n)))
          :else false)))

(defn- send! [cfg]
  (sut/chat {:model "haiku" :messages [{:role "system" :content soul} {:role "user" :content "ahoy"}]}
            "claude" cfg))

(describe "claude-cli private launch"
  (with dir (temp-dir))
  (with cfg {:command     (.getAbsolutePath (io/file @dir "claude"))
             :forward-env []
             :env         {"CLAUDE_CODE_OAUTH_TOKEN" token "REPORT" (.getAbsolutePath @dir)}})
  (before
    (sut/clear-stub!)
    (sut/clear-fake-cli!)
    (doto (io/file @dir "claude") (spit script) (.setExecutable true)))
  (after
    (doseq [file (.listFiles @dir)] (.delete file))
    (.delete @dir))

  (it "hands over the token on a descriptor, outside argv and the environment"
    (should= "aye" (:content (send! @cfg)))
    (should= token (report @dir "token"))
    (should-not-contain token (report @dir "env"))
    (should-not-contain token (report @dir "argv")))

  (it "hands over the system prompt in a private file, outside argv"
    (send! @cfg)
    (should= soul (report @dir "prompt"))
    (should-not-contain "Canary soul" (report @dir "argv"))
    (should (str/starts-with? (report @dir "prompt-mode") "-rw-------")))

  (it "has unlinked the token file by the time the CLI runs, and the prompt file once it ends"
    (send! @cfg)
    (should-not-contain "token-" (report @dir "private-dir"))
    (should (await-gone? (report @dir "prompt-path"))))

  (it "keeps the conversation on stdin"
    (send! @cfg)
    (should= "User: ahoy" (str/trim (report @dir "stdin"))))

  (it "reports the CLI's own exit code"
    (should-contain "3" (str (sut/probe! (assoc-in @cfg [:env "EXIT_CODE"] "3")))))

  (it "launches without a descriptor when there is no token"
    (send! (assoc-in @cfg [:env "CLAUDE_CODE_OAUTH_TOKEN"] ""))
    (should= nil (report @dir "token"))
    (should= soul (report @dir "prompt")))

  (it "still fails the launch, not the shell, when the command does not exist"
    (let [missing (.getAbsolutePath (io/file @dir "no-such-claude"))]
      (should= {:launch-failed true}
               (try (send! (assoc @cfg :command missing))
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
