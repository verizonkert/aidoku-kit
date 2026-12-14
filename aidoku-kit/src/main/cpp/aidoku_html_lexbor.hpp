#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <unordered_map>
#include <vector>

#include "lexbor/html/html.h"
#include "lexbor/css/css.h"
#include "lexbor/selectors/selectors.h"

namespace aidoku_html {

constexpr int32_t NATIVE_RID_BIT = 0x20000000;

inline bool is_native_rid(int32_t rid) {
    return rid > 0 && (rid & NATIVE_RID_BIT) != 0;
}

struct SharedDoc {
    lxb_html_document_t* doc = nullptr;
    std::string base_uri;
    explicit SharedDoc(lxb_html_document_t* d, std::string base)
        : doc(d), base_uri(std::move(base)) {}
    ~SharedDoc() {
        if (doc) lxb_html_document_destroy(doc);
    }
};

enum class EntryKind {
    Node,
    NodeList,
    Buffer,
};

struct HtmlEntry {
    EntryKind kind = EntryKind::Buffer;
    std::shared_ptr<SharedDoc> doc_ref;
    lxb_dom_node_t* node = nullptr;
    std::vector<lxb_dom_node_t*> nodes;
    std::string buffer;
};

class NativeHtmlStore {
public:
    NativeHtmlStore();
    ~NativeHtmlStore();

    int32_t parse(const char* html, size_t len, const char* base_url, size_t base_len);
    int32_t parse_fragment(const char* html, size_t len, const char* base_url, size_t base_len);

    void destroy(int32_t rid);
    int32_t buffer_len(int32_t rid) const;
    int32_t read_buffer(int32_t rid, uint8_t* dst, size_t dst_len) const;

    int32_t select(int32_t rid, const char* css, size_t len);
    int32_t select_first(int32_t rid, const char* css, size_t len);
    int32_t size(int32_t rid) const;
    int32_t get(int32_t rid, int32_t index);
    int32_t first(int32_t rid);
    int32_t last(int32_t rid);

    int32_t attr(int32_t rid, const char* key, size_t len);
    int32_t has_attr(int32_t rid, const char* key, size_t len) const;
    int32_t text(int32_t rid);
    int32_t untrimmed_text(int32_t rid);
    int32_t own_text(int32_t rid);
    int32_t html(int32_t rid);
    int32_t outer_html(int32_t rid);
    int32_t data(int32_t rid);
    int32_t base_uri(int32_t rid);
    int32_t id(int32_t rid);
    int32_t tag_name(int32_t rid);
    int32_t class_name(int32_t rid);
    int32_t has_class(int32_t rid, const char* cls, size_t len) const;
    int32_t children(int32_t rid);
    int32_t child_nodes(int32_t rid);
    int32_t parent(int32_t rid);
    int32_t siblings(int32_t rid);
    int32_t next(int32_t rid);
    int32_t previous(int32_t rid);
    int32_t kind(int32_t rid) const;

    int32_t put_buffer(std::string buf);

private:
    int32_t next_id_ = 1;
    std::unordered_map<int32_t, HtmlEntry> entries_;
    lxb_css_parser_t* css_parser_ = nullptr;
    lxb_selectors_t* selectors_ = nullptr;

    int32_t alloc_entry(HtmlEntry&& entry);
    const HtmlEntry* find_entry(int32_t rid) const;
    lxb_dom_node_t* first_node_of(const HtmlEntry* e) const;
};

} // namespace aidoku_html
