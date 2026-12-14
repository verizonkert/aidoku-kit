#include "aidoku_html_lexbor.hpp"

#include <algorithm>
#include <cctype>
#include <cstring>

namespace aidoku_html {

namespace {

std::string trim_ascii_ws(const std::string& s) {
    size_t start = 0;
    while (start < s.size() && std::isspace(static_cast<unsigned char>(s[start]))) {
        start++;
    }
    size_t end = s.size();
    while (end > start && std::isspace(static_cast<unsigned char>(s[end - 1]))) {
        end--;
    }
    std::string out;
    out.reserve(end - start);
    bool in_ws = false;
    for (size_t i = start; i < end; i++) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (std::isspace(c)) {
            if (!in_ws) {
                out.push_back(' ');
                in_ws = true;
            }
        } else {
            out.push_back(static_cast<char>(c));
            in_ws = false;
        }
    }
    return out;
}

void collect_text_recursive(lxb_dom_node_t* node, std::string& out) {
    if (!node) return;
    if (node->type == LXB_DOM_NODE_TYPE_TEXT) {
        auto* char_data = lxb_dom_interface_character_data(node);
        if (char_data && char_data->data.data && char_data->data.length > 0) {
            out.append(reinterpret_cast<const char*>(char_data->data.data), char_data->data.length);
        }
        return;
    }
    for (lxb_dom_node_t* ch = node->first_child; ch != nullptr; ch = ch->next) {
        collect_text_recursive(ch, out);
    }
}

lxb_status_t serialize_cb(const lxb_char_t* data, size_t len, void* ctx) {
    auto* out = static_cast<std::string*>(ctx);
    out->append(reinterpret_cast<const char*>(data), len);
    return LXB_STATUS_OK;
}

struct SelectCtx {
    std::vector<lxb_dom_node_t*>* out;
    bool stop_first;
};

lxb_status_t selector_cb(lxb_dom_node_t* node, lxb_css_selector_specificity_t, void* ctx) {
    auto* sctx = static_cast<SelectCtx*>(ctx);
    // Avoid duplicates when multiple selector branches match the same node
    if (std::find(sctx->out->begin(), sctx->out->end(), node) == sctx->out->end()) {
        sctx->out->push_back(node);
    }
    return sctx->stop_first ? LXB_STATUS_STOP : LXB_STATUS_OK;
}

std::string resolve_url(const std::string& base, const std::string& rel) {
    if (rel.empty() || base.empty()) return rel;
    if (rel.rfind("http://", 0) == 0 || rel.rfind("https://", 0) == 0 || rel.rfind("data:", 0) == 0) {
        return rel;
    }
    if (rel.rfind("//", 0) == 0) {
        size_t scheme_end = base.find("://");
        if (scheme_end != std::string::npos) {
            return base.substr(0, scheme_end + 1) + rel;
        }
        return "https:" + rel;
    }
    size_t scheme_end = base.find("://");
    if (scheme_end == std::string::npos) return rel;
    size_t host_start = scheme_end + 3;
    size_t path_start = base.find('/', host_start);
    std::string origin = (path_start == std::string::npos) ? base : base.substr(0, path_start);
    if (rel[0] == '/') {
        return origin + rel;
    }
    size_t last_slash = base.rfind('/');
    if (last_slash != std::string::npos && last_slash >= host_start) {
        return base.substr(0, last_slash + 1) + rel;
    }
    return origin + "/" + rel;
}

} // namespace

NativeHtmlStore::NativeHtmlStore() {
    css_parser_ = lxb_css_parser_create();
    if (css_parser_) {
        lxb_css_parser_init(css_parser_, nullptr);
    }
    selectors_ = lxb_selectors_create();
    if (selectors_) {
        lxb_selectors_init(selectors_);
    }
}

NativeHtmlStore::~NativeHtmlStore() {
    entries_.clear();
    if (selectors_) lxb_selectors_destroy(selectors_, true);
    if (css_parser_) lxb_css_parser_destroy(css_parser_, true);
}

int32_t NativeHtmlStore::alloc_entry(HtmlEntry&& entry) {
    int32_t rid = (next_id_++) | NATIVE_RID_BIT;
    entries_.emplace(rid, std::move(entry));
    return rid;
}

const HtmlEntry* NativeHtmlStore::find_entry(int32_t rid) const {
    auto it = entries_.find(rid);
    return it == entries_.end() ? nullptr : &it->second;
}

lxb_dom_node_t* NativeHtmlStore::first_node_of(const HtmlEntry* e) const {
    if (!e) return nullptr;
    if (e->kind == EntryKind::Node) return e->node;
    if (e->kind == EntryKind::NodeList && !e->nodes.empty()) return e->nodes[0];
    return nullptr;
}

int32_t NativeHtmlStore::put_buffer(std::string buf) {
    HtmlEntry e;
    e.kind = EntryKind::Buffer;
    e.buffer = std::move(buf);
    return alloc_entry(std::move(e));
}

int32_t NativeHtmlStore::parse(const char* html_data, size_t len, const char* base_url, size_t base_len) {
    lxb_html_document_t* doc = lxb_html_document_create();
    if (!doc) return -3;

    lxb_status_t status = lxb_html_document_parse(
        doc,
        reinterpret_cast<const lxb_char_t*>(html_data ? html_data : ""),
        len
    );
    if (status != LXB_STATUS_OK) {
        lxb_html_document_destroy(doc);
        return -3;
    }

    std::string base = (base_url && base_len > 0) ? std::string(base_url, base_len) : std::string();
    auto shared = std::make_shared<SharedDoc>(doc, std::move(base));

    HtmlEntry e;
    e.kind = EntryKind::Node;
    e.doc_ref = shared;
    e.node = lxb_dom_interface_node(doc);
    return alloc_entry(std::move(e));
}

int32_t NativeHtmlStore::parse_fragment(const char* html_data, size_t len, const char* base_url, size_t base_len) {
    // Parse as document and return body element for fragment queries
    lxb_html_document_t* doc = lxb_html_document_create();
    if (!doc) return -3;

    lxb_status_t status = lxb_html_document_parse(
        doc,
        reinterpret_cast<const lxb_char_t*>(html_data ? html_data : ""),
        len
    );
    if (status != LXB_STATUS_OK) {
        lxb_html_document_destroy(doc);
        return -3;
    }

    std::string base = (base_url && base_len > 0) ? std::string(base_url, base_len) : std::string();
    auto shared = std::make_shared<SharedDoc>(doc, std::move(base));

    HtmlEntry e;
    e.kind = EntryKind::Node;
    e.doc_ref = shared;
    e.node = doc->body ? lxb_dom_interface_node(doc->body) : lxb_dom_interface_node(doc);
    return alloc_entry(std::move(e));
}

void NativeHtmlStore::destroy(int32_t rid) {
    entries_.erase(rid);
}

int32_t NativeHtmlStore::buffer_len(int32_t rid) const {
    const HtmlEntry* e = find_entry(rid);
    if (!e || e->kind != EntryKind::Buffer) return -1;
    return static_cast<int32_t>(e->buffer.size());
}

int32_t NativeHtmlStore::read_buffer(int32_t rid, uint8_t* dst, size_t dst_len) const {
    const HtmlEntry* e = find_entry(rid);
    if (!e || e->kind != EntryKind::Buffer) return -1;
    if (dst_len < e->buffer.size()) return -2;
    if (!e->buffer.empty() && dst) {
        std::memcpy(dst, e->buffer.data(), e->buffer.size());
    }
    return 0;
}

int32_t NativeHtmlStore::select(int32_t rid, const char* css, size_t len) {
    const HtmlEntry* e = find_entry(rid);
    if (!e || !css_parser_ || !selectors_ || !css || len == 0) return -4;

    lxb_css_selector_list_t* list = lxb_css_selectors_parse(
        css_parser_,
        reinterpret_cast<const lxb_char_t*>(css),
        len
    );
    if (!list || css_parser_->status != LXB_STATUS_OK) {
        if (list) lxb_css_selector_list_destroy_memory(list);
        return -4;
    }

    std::vector<lxb_dom_node_t*> results;
    SelectCtx ctx{&results, false};

    if (e->kind == EntryKind::Node && e->node) {
        lxb_selectors_find(selectors_, e->node, list, selector_cb, &ctx);
    } else if (e->kind == EntryKind::NodeList) {
        for (lxb_dom_node_t* n : e->nodes) {
            if (n) lxb_selectors_find(selectors_, n, list, selector_cb, &ctx);
        }
    }

    lxb_css_selector_list_destroy_memory(list);

    HtmlEntry out;
    out.kind = EntryKind::NodeList;
    out.doc_ref = e->doc_ref;
    out.nodes = std::move(results);
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::select_first(int32_t rid, const char* css, size_t len) {
    const HtmlEntry* e = find_entry(rid);
    if (!e || !css_parser_ || !selectors_ || !css || len == 0) return -4;

    lxb_css_selector_list_t* list = lxb_css_selectors_parse(
        css_parser_,
        reinterpret_cast<const lxb_char_t*>(css),
        len
    );
    if (!list || css_parser_->status != LXB_STATUS_OK) {
        if (list) lxb_css_selector_list_destroy_memory(list);
        return -4;
    }

    std::vector<lxb_dom_node_t*> results;
    SelectCtx ctx{&results, true};

    if (e->kind == EntryKind::Node && e->node) {
        lxb_selectors_find(selectors_, e->node, list, selector_cb, &ctx);
    } else if (e->kind == EntryKind::NodeList) {
        for (lxb_dom_node_t* n : e->nodes) {
            if (n) {
                lxb_selectors_find(selectors_, n, list, selector_cb, &ctx);
                if (!results.empty()) break;
            }
        }
    }

    lxb_css_selector_list_destroy_memory(list);

    if (results.empty()) return -5;

    HtmlEntry out;
    out.kind = EntryKind::Node;
    out.doc_ref = e->doc_ref;
    out.node = results[0];
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::size(int32_t rid) const {
    const HtmlEntry* e = find_entry(rid);
    if (!e) return 0;
    if (e->kind == EntryKind::NodeList) return static_cast<int32_t>(e->nodes.size());
    if (e->kind == EntryKind::Node && e->node) return 1;
    return 0;
}

int32_t NativeHtmlStore::get(int32_t rid, int32_t index) {
    const HtmlEntry* e = find_entry(rid);
    if (!e || index < 0) return -5;
    lxb_dom_node_t* target = nullptr;
    if (e->kind == EntryKind::NodeList) {
        if (static_cast<size_t>(index) < e->nodes.size()) target = e->nodes[index];
    } else if (e->kind == EntryKind::Node && index == 0) {
        target = e->node;
    }
    if (!target) return -5;

    HtmlEntry out;
    out.kind = EntryKind::Node;
    out.doc_ref = e->doc_ref;
    out.node = target;
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::first(int32_t rid) {
    return get(rid, 0);
}

int32_t NativeHtmlStore::last(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    if (!e) return -5;
    if (e->kind == EntryKind::NodeList && !e->nodes.empty()) {
        return get(rid, static_cast<int32_t>(e->nodes.size()) - 1);
    }
    if (e->kind == EntryKind::Node && e->node) return get(rid, 0);
    return -5;
}

int32_t NativeHtmlStore::attr(int32_t rid, const char* key, size_t len) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node || !key || len == 0) return -1;

    bool is_abs = (len > 4 && std::memcmp(key, "abs:", 4) == 0);
    const char* attr_name = is_abs ? (key + 4) : key;
    size_t attr_len = is_abs ? (len - 4) : len;

    if (node->type != LXB_DOM_NODE_TYPE_ELEMENT) return put_buffer("");
    auto* el = lxb_dom_interface_element(node);

    size_t val_len = 0;
    const lxb_char_t* val = lxb_dom_element_get_attribute(
        el,
        reinterpret_cast<const lxb_char_t*>(attr_name),
        attr_len,
        &val_len
    );
    if (!val || val_len == 0) return put_buffer("");

    std::string str(reinterpret_cast<const char*>(val), val_len);
    if (is_abs && e->doc_ref) {
        str = resolve_url(e->doc_ref->base_uri, str);
    }
    return put_buffer(std::move(str));
}

int32_t NativeHtmlStore::has_attr(int32_t rid, const char* key, size_t len) const {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node || node->type != LXB_DOM_NODE_TYPE_ELEMENT || !key || len == 0) return 0;
    auto* el = lxb_dom_interface_element(node);
    return lxb_dom_element_has_attribute(el, reinterpret_cast<const lxb_char_t*>(key), len) ? 1 : 0;
}

int32_t NativeHtmlStore::text(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    if (!e) return -1;
    std::string raw;
    if (e->kind == EntryKind::Node && e->node) {
        collect_text_recursive(e->node, raw);
    } else if (e->kind == EntryKind::NodeList) {
        for (size_t i = 0; i < e->nodes.size(); i++) {
            if (i > 0) raw.push_back(' ');
            collect_text_recursive(e->nodes[i], raw);
        }
    } else {
        return -1;
    }
    return put_buffer(trim_ascii_ws(raw));
}

int32_t NativeHtmlStore::untrimmed_text(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -1;
    std::string raw;
    collect_text_recursive(node, raw);
    return put_buffer(std::move(raw));
}

int32_t NativeHtmlStore::own_text(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -1;
    std::string raw;
    for (lxb_dom_node_t* ch = node->first_child; ch != nullptr; ch = ch->next) {
        if (ch->type == LXB_DOM_NODE_TYPE_TEXT) {
            auto* char_data = lxb_dom_interface_character_data(ch);
            if (char_data && char_data->data.data && char_data->data.length > 0) {
                raw.append(reinterpret_cast<const char*>(char_data->data.data), char_data->data.length);
            }
        }
    }
    return put_buffer(trim_ascii_ws(raw));
}

int32_t NativeHtmlStore::html(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -1;
    std::string out;
    lxb_html_serialize_deep_cb(node, serialize_cb, &out);
    return put_buffer(std::move(out));
}

int32_t NativeHtmlStore::outer_html(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -1;
    std::string out;
    lxb_html_serialize_tree_cb(node, serialize_cb, &out);
    return put_buffer(std::move(out));
}

int32_t NativeHtmlStore::data(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return put_buffer("");
    std::string raw;
    collect_text_recursive(node, raw);
    return put_buffer(std::move(raw));
}

int32_t NativeHtmlStore::base_uri(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    if (!e || !e->doc_ref) return -1;
    return put_buffer(e->doc_ref->base_uri);
}

int32_t NativeHtmlStore::id(int32_t rid) {
    return attr(rid, "id", 2);
}

int32_t NativeHtmlStore::tag_name(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node || node->type != LXB_DOM_NODE_TYPE_ELEMENT) return -1;
    size_t len = 0;
    const lxb_char_t* name = lxb_dom_element_qualified_name(lxb_dom_interface_element(node), &len);
    if (!name || len == 0) return put_buffer("");
    return put_buffer(std::string(reinterpret_cast<const char*>(name), len));
}

int32_t NativeHtmlStore::class_name(int32_t rid) {
    return attr(rid, "class", 5);
}

int32_t NativeHtmlStore::has_class(int32_t rid, const char* cls, size_t len) const {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node || node->type != LXB_DOM_NODE_TYPE_ELEMENT || !cls || len == 0) return 0;
    size_t val_len = 0;
    const lxb_char_t* val = lxb_dom_element_get_attribute(
        lxb_dom_interface_element(node),
        reinterpret_cast<const lxb_char_t*>("class"),
        5,
        &val_len
    );
    if (!val || val_len < len) return 0;
    const char* s = reinterpret_cast<const char*>(val);
    size_t i = 0;
    while (i < val_len) {
        while (i < val_len && std::isspace(static_cast<unsigned char>(s[i]))) i++;
        size_t start = i;
        while (i < val_len && !std::isspace(static_cast<unsigned char>(s[i]))) i++;
        if (i - start == len && std::memcmp(s + start, cls, len) == 0) return 1;
    }
    return 0;
}

int32_t NativeHtmlStore::children(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -1;
    HtmlEntry out;
    out.kind = EntryKind::NodeList;
    out.doc_ref = e->doc_ref;
    for (lxb_dom_node_t* ch = node->first_child; ch != nullptr; ch = ch->next) {
        if (ch->type == LXB_DOM_NODE_TYPE_ELEMENT) {
            out.nodes.push_back(ch);
        }
    }
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::child_nodes(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -1;
    HtmlEntry out;
    out.kind = EntryKind::NodeList;
    out.doc_ref = e->doc_ref;
    for (lxb_dom_node_t* ch = node->first_child; ch != nullptr; ch = ch->next) {
        out.nodes.push_back(ch);
    }
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::parent(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node || !node->parent) return -5;
    HtmlEntry out;
    out.kind = EntryKind::Node;
    out.doc_ref = e->doc_ref;
    out.node = node->parent;
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::siblings(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node || !node->parent) return -1;
    HtmlEntry out;
    out.kind = EntryKind::NodeList;
    out.doc_ref = e->doc_ref;
    for (lxb_dom_node_t* ch = node->parent->first_child; ch != nullptr; ch = ch->next) {
        if (ch != node && ch->type == LXB_DOM_NODE_TYPE_ELEMENT) {
            out.nodes.push_back(ch);
        }
    }
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::next(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -5;
    lxb_dom_node_t* cur = node->next;
    while (cur && cur->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        cur = cur->next;
    }
    if (!cur) return -5;
    HtmlEntry out;
    out.kind = EntryKind::Node;
    out.doc_ref = e->doc_ref;
    out.node = cur;
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::previous(int32_t rid) {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return -5;
    lxb_dom_node_t* cur = node->prev;
    while (cur && cur->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        cur = cur->prev;
    }
    if (!cur) return -5;
    HtmlEntry out;
    out.kind = EntryKind::Node;
    out.doc_ref = e->doc_ref;
    out.node = cur;
    return alloc_entry(std::move(out));
}

int32_t NativeHtmlStore::kind(int32_t rid) const {
    const HtmlEntry* e = find_entry(rid);
    lxb_dom_node_t* node = first_node_of(e);
    if (!node) return 1;
    switch (node->type) {
        case LXB_DOM_NODE_TYPE_DOCUMENT: return 0;
        case LXB_DOM_NODE_TYPE_ELEMENT: return 1;
        case LXB_DOM_NODE_TYPE_TEXT: return 2;
        case LXB_DOM_NODE_TYPE_COMMENT: return 3;
        default: return 1;
    }
}

} // namespace aidoku_html
