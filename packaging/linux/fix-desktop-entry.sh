#!/bin/sh
# Rewrites RingMASTER .desktop entries: Name, Categories with a trailing semicolon,
# and StartupWMClass. jpackage names the entry from the package name, so release
# packages are patched here. A symbolic link is not followed.
set -eu

WM_CLASS=local-ringleader-desktop-MainKt

fix_one() {
  file=$1
  if [ -L "$file" ]; then
    echo "refusing to edit a symlink: $file" >&2
    exit 1
  fi
  tmp=$(mktemp)
  awk '
    BEGIN { name=0; cat=0; wm=0 }
    /^Name=/ { print "Name=RingMASTER"; name=1; next }
    /^Categories=/ {
      line = $0
      if (substr(line, length(line), 1) != ";") line = line ";"
      print line
      cat = 1
      next
    }
    /^StartupWMClass=/ { print "StartupWMClass=local-ringleader-desktop-MainKt"; wm=1; next }
    { print }
    END {
      if (!name) print "Name=RingMASTER"
      if (!cat) print "Categories=System;"
      if (!wm) print "StartupWMClass=local-ringleader-desktop-MainKt"
    }
  ' "$file" > "$tmp"
  # Write through the existing file, so its mode and owner stay as packaged. mktemp's file is private (0600),
  # and moving it into place would leave a menu entry only root can read.
  cat "$tmp" > "$file"
  rm -f "$tmp"
}

require_one() {
  file=$1
  grep -qx 'Name=RingMASTER' "$file"
  grep -Eq '^Categories=.*;$' "$file"
  grep -qx "StartupWMClass=${WM_CLASS}" "$file"
  # Every user has to be able to read a menu entry.
  if [ -z "$(find "$file" -perm -004)" ]; then
    echo "not readable by everyone: $file" >&2
    exit 1
  fi
}

# Filter for an RPM %preun section. jpackage removes the menu entry there unconditionally, but on an upgrade rpm
# runs the new package's %post first and the old package's %preun after it, so the entry would vanish with every
# upgrade. The removal is kept for a real uninstall only (first argument 0).
guard_preun() {
  awk '
    /^xdg-[a-z-]+ uninstall / { print "if [ \"$1\" = 0 ]; then " $0 "; fi"; next }
    { print }
  '
}

desktop_list() {
  dir=$1
  list=$(mktemp)
  find "$dir" -type f -name '*.desktop' > "$list"
  if [ ! -s "$list" ]; then
    echo "no desktop file under $dir" >&2
    rm -f "$list"
    exit 1
  fi
  printf '%s' "$list"
}

fix_tree() {
  dir=$1
  list=$(desktop_list "$dir")
  while IFS= read -r desktop; do
    sh "$0" --file "$desktop" || exit 1
    sh "$0" --require "$desktop" || exit 1
  done < "$list"
  rm -f "$list"
}

require_tree() {
  dir=$1
  list=$(desktop_list "$dir")
  while IFS= read -r desktop; do
    sh "$0" --require "$desktop" || exit 1
  done < "$list"
  rm -f "$list"
}

case ${1:-} in
  --file)
    fix_one "$2"
    ;;
  --require)
    require_one "$2"
    ;;
  --dir)
    fix_tree "$2"
    ;;
  --deb)
    pkg=$2
    work=$(mktemp -d)
    dpkg-deb -R "$pkg" "$work"
    fix_tree "$work"
    dpkg-deb -b "$work" "$pkg"
    rm -rf "$work"
    ;;
  --rpm)
    # Absolute: rpmrebuild and the check below run from other directories.
    pkg=$(CDPATH= cd "$(dirname "$2")" && pwd)/$(basename "$2")
    self=$(CDPATH= cd "$(dirname "$0")" && pwd)/$(basename "$0")
    stamp=$(mktemp)
    touch "$stamp"
    # rpmrebuild runs this command from the directory it was started in, with the unpacked package tree in
    # RPM_BUILD_ROOT. --dir fixes and checks every entry there and fails when there is none.
    change="sh '$self' --dir \"\$RPM_BUILD_ROOT\""
    rpmrebuild --batch --package --notest-install --change-spec-preun "sh '$self' --guard-preun" --change-files "$change" "$pkg"
    new=$(find "$HOME/rpmbuild/RPMS" -type f -name '*.rpm' -newer "$stamp" | head -n 1)
    if [ -z "$new" ]; then
      echo "rpmrebuild did not leave a package under \$HOME/rpmbuild/RPMS" >&2
      find "$HOME/rpmbuild" -type f -name '*.rpm' >&2 || true
      exit 1
    fi
    cp -f "$new" "$pkg"
    verify=$(mktemp -d)
    (cd "$verify" && rpm2cpio "$pkg" | cpio -id >/dev/null)
    require_tree "$verify"
    if rpm -qp --scripts "$pkg" | grep -Eq '^xdg-[a-z-]+ uninstall '; then
      echo "the rebuilt package still removes its menu entry on upgrade" >&2
      exit 1
    fi
    rm -rf "$verify" "$stamp"
    ;;
  --guard-preun)
    guard_preun
    ;;
  --self-check)
    dir=$(mktemp -d)
    printf '%s\n' '[Desktop Entry]' 'Name=ringmaster' 'Categories=System' 'Type=Application' > "$dir/a.desktop"
    printf '%s\n' '[Desktop Entry]' 'Type=Application' > "$dir/b.desktop"
    # The modes a package carries, whatever this shell's umask is.
    chmod 644 "$dir/a.desktop" "$dir/b.desktop"
    sh "$0" --dir "$dir"
    guarded=$(printf '%s\n' '%preun -p /bin/sh' 'package_type=rpm' 'xdg-desktop-menu uninstall /opt/x/lib/x.desktop' | sh "$0" --guard-preun)
    printf '%s\n' "$guarded" | grep -qx 'if \[ "$1" = 0 \]; then xdg-desktop-menu uninstall /opt/x/lib/x.desktop; fi'
    printf '%s\n' "$guarded" | grep -qx 'package_type=rpm'
    rm -rf "$dir"
    ;;
  *)
    echo "Use --file, --require, --dir, --deb, --rpm, --guard-preun or --self-check" >&2
    exit 1
    ;;
esac
