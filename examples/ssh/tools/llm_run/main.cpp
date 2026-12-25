// The app's language models on a PC, asked as the phone asks them (Llm.kt's prompt, llm_jni.cpp's sampler; only the seed
// is fixed): one answer for each prompt in a folder. For the "notes" job of vox-verify.
// Usage: llm_run MODEL.gguf PROMPTS ANSWERS CTX [no-think]   PROMPTS/system.txt: the instructions, opening.txt: how each answer
// opens; no-think: Model.prefill
#include <llama.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

namespace fs = std::filesystem;

static std::string read(const fs::path &p) {
  std::ifstream f(p, std::ios::binary);
  std::stringstream s;
  s << f.rdbuf();
  return s.str();
}

// What the phone shows of an answer: without its thinking.
static std::string visible(const std::string &s) {
  const size_t open = s.find("<think>"), close = s.find("</think>");
  if (close != std::string::npos) return (open < close ? s.substr(0, open) : "") + s.substr(close + 8);
  return open == std::string::npos ? s : s.substr(0, open);
}

int main(int argc, char **argv) {
  if (argc < 5) {
    fprintf(stderr, "usage: llm_run MODEL.gguf PROMPTS ANSWERS CTX [no-think]\n");
    return 2;
  }
  llama_log_set([](ggml_log_level level, const char *text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) fputs(text, stderr);
  }, nullptr);
  llama_backend_init();
  llama_model *m = llama_model_load_from_file(argv[1], llama_model_default_params());
  if (!m) return 1;
  auto cp = llama_context_default_params();
  cp.n_ctx = static_cast<uint32_t>(std::stoi(argv[4]));
  cp.n_batch = cp.n_ubatch = 512;
  cp.n_threads = cp.n_threads_batch = static_cast<int>(std::max(1u, std::thread::hardware_concurrency()));
  llama_context *c = llama_init_from_model(m, cp);
  if (!c) return 1;
  const llama_vocab *v = llama_model_get_vocab(m);
  const fs::path prompts = argv[2], answers = argv[3];
  const std::string system = read(prompts / "system.txt"), opening = read(prompts / "opening.txt");
  const std::string think = argc > 5 ? "<think>\n\n</think>\n\n" : "";
  fs::create_directories(answers);
  for (const auto &e : fs::directory_iterator(prompts)) {
    if (e.path().filename() == "system.txt" || e.path().filename() == "opening.txt") continue;
    const std::string p = "<|im_start|>system\n" + system + "<|im_end|>\n<|im_start|>user\n" + read(e.path()) +
                          "<|im_end|>\n<|im_start|>assistant\n" + think + opening;
    std::vector<llama_token> t(p.size() + 8);
    const int n = llama_tokenize(v, p.data(), static_cast<int32_t>(p.size()), t.data(), static_cast<int32_t>(t.size()), true, true);
    if (n <= 0) return 1;
    llama_memory_clear(llama_get_memory(c), true);
    const auto t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < n; i += 512)
      if (llama_decode(c, llama_batch_get_one(t.data() + i, std::min(512, n - i)))) return 1;
    llama_sampler *s = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(s, llama_sampler_init_penalties(llama_vocab_n_tokens(v), 64, 1.05f, 0.f, 0.f));
    llama_sampler_chain_add(s, llama_sampler_init_min_p(0.15f, 1));
    llama_sampler_chain_add(s, llama_sampler_init_temp(0.2f));
    llama_sampler_chain_add(s, llama_sampler_init_dist(7));
    std::string out;
    char buf[256];
    int made = 0;
    for (; made < 700; made++) {
      llama_token k = llama_sampler_sample(s, c, -1);
      if (llama_vocab_is_eog(v, k)) break;
      const int len = llama_token_to_piece(v, k, buf, sizeof(buf), 0, false);
      if (len > 0) out.append(buf, static_cast<size_t>(len));
      if (llama_decode(c, llama_batch_get_one(&k, 1))) break;
    }
    llama_sampler_free(s);
    std::ofstream(answers / e.path().filename(), std::ios::binary) << opening << visible(out);
    const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    printf("%s: %d tokens read, %d written, %.0f s\n", e.path().filename().c_str(), n, made, secs);
    fflush(stdout);
  }
  llama_free(c);
  llama_model_free(m);
  return 0;
}
