cmake_minimum_required(VERSION 3.22.1)
project(namedrop_nfchook CXX)

# The native half of the LSPosed NFC coexist module (see nd_nfc_hook.cpp). Loaded only into
# com.google.android.nfc by LSPosed, never by the app itself.
add_library(namedrop_nfchook SHARED nd_nfc_hook.cpp)
set_target_properties(namedrop_nfchook PROPERTIES CXX_STANDARD 20 CXX_VISIBILITY_PRESET hidden)
target_link_libraries(namedrop_nfchook log dl)
