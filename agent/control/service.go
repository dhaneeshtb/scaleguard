package main

// Keeping the agent running across restarts of the machine: -install writes a service definition for the system's own
// service manager (systemd on Linux, launchd on macOS) and starts it; -uninstall stops and removes it. The agent's
// folder (identity, apps.json, audit log) is never touched by either.

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"runtime"
	"strings"
)

type service struct {
	path, content   string
	enable, disable [][]string // commands, program first
	note            string
}

const serviceName = "scaleguard-agent"
const launchLabel = "in.scaleguard.control-agent"

func xmlText(s string) string {
	return strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;").Replace(s)
}

// serviceFor says what to write and run on this kind of machine. runAs is the user the agent should run as when
// installed by root (the one who called sudo); uid is the current user's id.
func serviceFor(goos string, root bool, exe, dir, home, runAs, uid string) (service, error) {
	switch goos {
	case "linux":
		unit := "[Unit]\nDescription=ScaleGuard control agent\nAfter=network-online.target\nWants=network-online.target\n\n" +
			"[Service]\nExecStart=\"" + exe + "\" -dir \"" + dir + "\"\nRestart=always\nRestartSec=5\n"
		if root {
			if runAs != "" {
				unit += "User=" + runAs + "\n"
			}
			return service{path: "/etc/systemd/system/" + serviceName + ".service", content: unit + "\n[Install]\nWantedBy=multi-user.target\n",
				enable:  [][]string{{"systemctl", "daemon-reload"}, {"systemctl", "enable", "--now", serviceName + ".service"}},
				disable: [][]string{{"systemctl", "disable", "--now", serviceName + ".service"}}}, nil
		}
		return service{path: filepath.Join(home, ".config/systemd/user", serviceName+".service"), content: unit + "\n[Install]\nWantedBy=default.target\n",
			enable:  [][]string{{"systemctl", "--user", "daemon-reload"}, {"systemctl", "--user", "enable", "--now", serviceName + ".service"}},
			disable: [][]string{{"systemctl", "--user", "disable", "--now", serviceName + ".service"}},
			note:    "It runs while you are logged in. To keep it running after you log out: sudo loginctl enable-linger " + runAs}, nil
	case "darwin":
		plist := "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n" +
			"<plist version=\"1.0\"><dict>\n  <key>Label</key><string>" + launchLabel + "</string>\n" +
			"  <key>ProgramArguments</key><array><string>" + xmlText(exe) + "</string><string>-dir</string><string>" + xmlText(dir) + "</string></array>\n" +
			"  <key>RunAtLoad</key><true/>\n  <key>KeepAlive</key><true/>\n" +
			"  <key>StandardOutPath</key><string>" + xmlText(filepath.Join(dir, "agent.log")) + "</string>\n" +
			"  <key>StandardErrorPath</key><string>" + xmlText(filepath.Join(dir, "agent.log")) + "</string>\n</dict></plist>\n"
		return service{path: filepath.Join(home, "Library/LaunchAgents", launchLabel+".plist"), content: plist,
			enable:  [][]string{{"launchctl", "bootstrap", "gui/" + uid, filepath.Join(home, "Library/LaunchAgents", launchLabel+".plist")}},
			disable: [][]string{{"launchctl", "bootout", "gui/" + uid + "/" + launchLabel}},
			note:    "It runs while you are logged in to this Mac; its output goes to " + filepath.Join(dir, "agent.log")}, nil
	}
	return service{}, errors.New("installing as a service is supported on Linux (systemd) and macOS; on this system, start the agent from your own service manager")
}

func runAll(cmds [][]string, stopOnError bool) error {
	for _, c := range cmds {
		out, err := exec.Command(c[0], c[1:]...).CombinedOutput()
		if err != nil && stopOnError {
			return fmt.Errorf("%s: %v %s", strings.Join(c, " "), err, strings.TrimSpace(string(out)))
		}
	}
	return nil
}

// manageService carries out -install or -uninstall and returns what to tell the person.
func manageService(install bool, dir string) (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", err
	}
	exe, _ = filepath.EvalSymlinks(exe)
	dir, _ = filepath.Abs(dir)
	home, _ := os.UserHomeDir()
	u, _ := user.Current()
	runAs, uid := os.Getenv("SUDO_USER"), ""
	if u != nil {
		uid = u.Uid
		if runAs == "" {
			runAs = u.Username
		}
	}
	s, err := serviceFor(runtime.GOOS, os.Geteuid() == 0, exe, dir, home, runAs, uid)
	if err != nil {
		return "", err
	}
	if !install {
		runAll(s.disable, false) // not running, or never installed: nothing to stop
		if err := os.Remove(s.path); err != nil && !os.IsNotExist(err) {
			return "", err
		}
		return "The service is removed. The agent's own folder was left as it is: " + dir + " (delete it to remove this machine's identity and records).", nil
	}
	if _, err := os.Stat(filepath.Join(dir, "identity.json")); err != nil {
		return "", errors.New("enrol first: start the agent once with the command from the Agents page, stop it, then install")
	}
	if err := os.MkdirAll(filepath.Dir(s.path), 0o755); err != nil {
		return "", err
	}
	if err := os.WriteFile(s.path, []byte(s.content), 0o644); err != nil {
		return "", err
	}
	if err := runAll(s.enable, true); err != nil {
		return "", fmt.Errorf("the service file is written (%s) but it could not be started: %w", s.path, err)
	}
	return strings.TrimSpace("The agent now starts with the machine (" + s.path + "). " + s.note), nil
}
