package main

import (
	"errors"
	"flag"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/apprelease"
)

// runApp is `link-callsvc app publish|show [--app link|gateway]`: the APK an
// app updates itself from. --app link (the default) is the Link app's (GET
// /v1/app/android); --app gateway is Link Gateway's, kept apart and served
// only to the paired Pixel on the Gateway listener. It works on the state
// directory directly, so it needs no running service and the service needs
// no restart.
func runApp(args []string) error {
	if len(args) < 1 {
		return errors.New("usage: link-callsvc app <publish|show> [--app link|gateway] ...")
	}
	sub, rest := args[0], args[1:]
	switch sub {
	case "publish":
		fs := flag.NewFlagSet("app publish", flag.ContinueOnError)
		stateDir := fs.String("state-dir", envOr("LINK_STATE_DIR", contract.DefaultStateDir), "Persistent state directory (0700)")
		app := fs.String("app", "link", "Which app: link (the Link app) or gateway (Link Gateway)")
		apk := fs.String("apk", "", "APK to publish (signed release build)")
		code := fs.Int("version-code", 0, "The APK's versionCode")
		name := fs.String("version-name", "", "The APK's versionName")
		notesFile := fs.String("notes-file", "", "Plain-text release notes (optional, at most 4000 characters)")
		force := fs.Bool("force", false, "Publish even when the version code is not higher than the published one")
		asJSON := fs.Bool("json", false, "Output JSON")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		if *apk == "" || *code < 1 || strings.TrimSpace(*name) == "" || fs.NArg() != 0 {
			return errors.New("usage: link-callsvc app publish [--app link|gateway] --apk <path> --version-code <n> --version-name <name> [--notes-file <file>] [--force]")
		}
		store, label, err := appStore(*app, *stateDir)
		if err != nil {
			return err
		}
		var notes string
		if *notesFile != "" {
			b, err := os.ReadFile(*notesFile)
			if err != nil {
				return fmt.Errorf("notes: %w", err)
			}
			notes = string(b)
		}
		rel, err := store.Publish(apprelease.PublishRequest{
			APKPath: *apk, VersionCode: *code, VersionName: *name, Notes: notes, Force: *force, Now: time.Now(),
		})
		if err != nil {
			return err
		}
		if *asJSON {
			return printJSON(rel)
		}
		fmt.Printf("published %s %s (%d): %d bytes sha256=%s\n", label, rel.VersionName, rel.VersionCode, rel.SizeBytes, rel.SHA256)
		return nil

	case "show":
		fs := flag.NewFlagSet("app show", flag.ContinueOnError)
		stateDir := fs.String("state-dir", envOr("LINK_STATE_DIR", contract.DefaultStateDir), "Persistent state directory (0700)")
		app := fs.String("app", "link", "Which app: link (the Link app) or gateway (Link Gateway)")
		asJSON := fs.Bool("json", false, "Output JSON")
		if err := fs.Parse(rest); err != nil {
			return err
		}
		if fs.NArg() != 0 {
			return errors.New("usage: link-callsvc app show [--app link|gateway] [--json]")
		}
		store, label, err := appStore(*app, *stateDir)
		if err != nil {
			return err
		}
		rel, err := store.Current()
		if errors.Is(err, apprelease.ErrNotPublished) {
			if *asJSON {
				return printJSON(nil)
			}
			fmt.Printf("no %s release published\n", label)
			return nil
		}
		if err != nil {
			return err
		}
		if *asJSON {
			return printJSON(rel)
		}
		fmt.Printf("%s %s (%d)\n", label, rel.VersionName, rel.VersionCode)
		fmt.Printf("published: %s\n", rel.PublishedAt.Format(time.RFC3339))
		fmt.Printf("size:      %d bytes\n", rel.SizeBytes)
		fmt.Printf("sha256:    %s\n", rel.SHA256)
		fmt.Printf("files:     %s\n", store.Dir())
		if rel.ReleaseNotes != "" {
			fmt.Printf("notes:\n%s\n", rel.ReleaseNotes)
		}
		return nil
	default:
		return fmt.Errorf("unknown app subcommand: %s (use publish or show)", sub)
	}
}

// appStore is the release store --app names, and the word for it in output
// ("android" for the Link app, as before; "gateway" for Link Gateway).
func appStore(app, stateDir string) (*apprelease.Store, string, error) {
	switch app {
	case "link":
		return apprelease.New(stateDir), "android", nil
	case "gateway":
		return apprelease.NewGateway(stateDir), "gateway", nil
	}
	return nil, "", fmt.Errorf("unknown --app %q (use link or gateway)", app)
}
