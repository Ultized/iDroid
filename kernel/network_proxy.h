// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstdlib>
#include <cstring>
#include <string>
#include <string_view>

#include "../guest/installer/adhoc_sign.h"

namespace idroid::network_proxy {

// SystemConfiguration's SystemConfig/ProxyAgent carries a plist array of
// proxy dictionaries (configd's config_agent_info.h and SCProxies.c).
// fwprep aligns the managed en0 service with the ID published by idroid-dns.
constexpr size_t kMaxData = 4096;
constexpr char kDirectory[] = "/Library/Preferences/SystemConfiguration";

inline std::string from_preferences(std::string_view xml) {
  AdhocPlistVal* doc = nullptr;
  if (!adhoc_plist_parse_xml(reinterpret_cast<const uint8_t*>(xml.data()), xml.size(), &doc)) return {};
  const auto get = adhoc_plist_dict_find;
  const auto* services = get(doc, "NetworkServices");
  const auto* service = get(services, "dev.idroid.en0");
  const auto* dev = get(get(service, "Interface"), "DeviceName");
  const auto* proxies = get(service, "Proxies");
  const auto* current = get(doc, "CurrentSet");
  const std::string_view path = current && current->kind == ADHOC_PLIST_STRING ? current->u.s : "";
  const auto* set = path.starts_with("/Sets/") ? get(get(doc, "Sets"), path.data() + 6) : nullptr;
  const auto* links = get(get(set, "Network"), "Service");
  const auto* link = get(get(links, "dev.idroid.en0"), "__LINK__");
  auto enabled = [&](const char* key) {
    const auto* val = get(proxies, key);
    return val && ((val->kind == ADHOC_PLIST_INT && val->u.i == 1) ||
                   (val->kind == ADHOC_PLIST_BOOL && val->u.b));
  };
  std::string result;
  if (dev && dev->kind == ADHOC_PLIST_STRING && !strcmp(dev->u.s, "en0") &&
      link && link->kind == ADHOC_PLIST_STRING && !strcmp(link->u.s, "/NetworkServices/dev.idroid.en0") &&
      !get(service, "__INACTIVE__") && !get(proxies, "__INACTIVE__") &&
      (enabled("HTTPEnable") || enabled("HTTPSEnable") || enabled("SOCKSEnable") ||
       enabled("ProxyAutoConfigEnable") || enabled("ProxyAutoDiscoveryEnable"))) {
    AdhocBytes bytes{};
    adhoc_bytes_str(&bytes, "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><array>");
    adhoc_plist_emit_xml_val(&bytes, proxies, 0);
    adhoc_bytes_str(&bytes, "</array></plist>");
    if (!bytes.failed && bytes.len <= kMaxData)
      result.assign(reinterpret_cast<const char*>(bytes.data), bytes.len);
    free(bytes.data);
  }
  adhoc_plist_free(doc);
  return result;
}

// Serialized with the route snapshot. configd replaces preferences atomically.
// Only parse on change, including when the file appears after the first boot.
class Cache {
 public:
  std::string_view read_for(const char* root, bool notified) {
    const auto file = std::string(root) + kDirectory + "/preferences.plist";
    struct stat st{};
    if (lstat(file.c_str(), &st) != 0 || !S_ISREG(st.st_mode) || st.st_size <= 0 || st.st_size > 262144)
      return {};
    // Switching an enable flag from 1 to 0 can leave both size and mtime
    // unchanged on a fast in-place rewrite. Trust the directory notification.
    if (!notified && st.st_ino == last_.st_ino && st.st_dev == last_.st_dev && st.st_size == last_.st_size &&
        st.st_mtim.tv_sec == last_.st_mtim.tv_sec && st.st_mtim.tv_nsec == last_.st_mtim.tv_nsec)
      return data_;
    int fd = open(file.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return data_;
    std::string xml(static_cast<size_t>(st.st_size), '\0');
    ssize_t n = read(fd, xml.data(), xml.size());
    close(fd);
    if (n == st.st_size) {
      data_ = from_preferences(xml);
      last_ = st;
    }
    return data_;
  }

 private:
  struct stat last_{};
  std::string data_;
};
}  // namespace idroid::network_proxy
