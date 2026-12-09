# Builds libhev-socks5-tunnel.so from the hev-socks5-tunnel sources.
# The GitHub Actions workflow clones hev-socks5-tunnel (recursive, pinned
# tag) into ./hev-socks5-tunnel before building. For a local build, do:
#   git clone --recursive -b 2.9.3 https://github.com/heiher/hev-socks5-tunnel \
#       app/src/main/jni/hev-socks5-tunnel
LOCAL_PATH := $(call my-dir)
include $(LOCAL_PATH)/hev-socks5-tunnel/Android.mk
