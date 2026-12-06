Default Bundled Model (1 GB RAM legacy phones such as Moto E2 4G LTE):
  Download `vosk-model-small-hi-0.22` (~42 MB) from https://alphacephei.com/vosk/models
  Extract its contents directly into:
    app/src/main/assets/vosk-model/

  Expected files:
    app/src/main/assets/vosk-model/am/final.mdl
    app/src/main/assets/vosk-model/conf/mfcc.conf
    app/src/main/assets/vosk-model/conf/model.conf
    app/src/main/assets/vosk-model/graph/Gr.fst (or HCLr.fst / HCLG.fst)
    app/src/main/assets/vosk-model/ivector/final.dubm

Optional External Storage Override (High-RAM devices such as Galaxy A50s):
  Place either of the full models in the app's external files directory (no extra permissions needed):
    Android/data/com.aistudio.callrelay.vkmxqt/files/vosk-model-hi-0.22/
    Android/data/com.aistudio.callrelay.vkmxqt/files/vosk-model-en-in-0.5/
  OfflineVoiceDetector automatically prioritizes the external model when present.
