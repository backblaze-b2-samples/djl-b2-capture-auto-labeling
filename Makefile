# Verified model download (pinned Hugging Face revision), tests and demo.
MODEL_URL = https://huggingface.co/onnx-community/rtdetr_r18vd/resolve/f2bee7444f4c29003df7e9ef07c4c1c6632eca6f/onnx/model.onnx
MODEL_SHA256 = 11843b02455cc24009aed24d4c40db721b1093be5ccd6bbe7b9c441abb1d0558

.PHONY: setup test demo annotate clean
setup:
	@mkdir -p .local/model
	@if [ ! -f .local/model/model.onnx ]; then curl -fsSL -o .local/model/model.onnx "$(MODEL_URL)"; fi
	@echo "$(MODEL_SHA256)  .local/model/model.onnx" | shasum -a 256 -c -

test: setup
	./gradlew test --rerun-tasks

demo: setup
	./gradlew -q run --args=demo

annotate:
	./gradlew -q run --args=annotate

clean:
	./gradlew clean
	rm -rf .local/cache .local/demo-out
