package main

import (
	"flag"
	"fmt"
	"io"
	"os"
	"strings"
	"time"
)

// Config holds every server option. Flags, environment variables and docs/CONFIG.md
// all come from the definitions in bind(), so they cannot disagree.
type Config struct {
	Addr, Data, Host, Origins                            string
	Tick, Grace, Save                                    time.Duration
	MaxPeers, MaxTopics, MaxEntities, MaxValue, RateMsgs int
}

func (c *Config) bind(fs *flag.FlagSet) {
	fs.StringVar(&c.Addr, "addr", ":8080", "Address to listen on.")
	fs.StringVar(&c.Data, "data", "./data", "Directory for saved worlds, one file per topic. Empty string keeps everything in memory only.")
	fs.StringVar(&c.Host, "host", "", "Public host name (with port if not 443/80) that clients connect to. Set it when a reverse proxy changes the Host header. Empty uses the Host header.")
	fs.StringVar(&c.Origins, "origins", "*", "Comma-separated page origins allowed to connect, for example https://my.game. * allows any.")
	fs.DurationVar(&c.Tick, "tick", 66*time.Millisecond, "How often changes are sent to clients. It is also the default send interval of the client.")
	fs.DurationVar(&c.Grace, "grace", 10*time.Second, "How long a dropped client keeps its id, claims and session entities. A clean leave has no grace.")
	fs.DurationVar(&c.Save, "save", 5*time.Second, "How often changed worlds are written to disk. A crash can lose up to this much.")
	fs.IntVar(&c.MaxPeers, "max-peers", 100, "Clients per topic.")
	fs.IntVar(&c.MaxTopics, "max-topics", 1000, "Topics in memory at once. A topic leaves memory when its last client does.")
	fs.IntVar(&c.MaxEntities, "max-entities", 10000, "Entities per topic.")
	fs.IntVar(&c.MaxValue, "max-value", 16384, "Largest entity value or event payload, in bytes of JSON.")
	fs.IntVar(&c.RateMsgs, "rate", 200, "Messages per second accepted from one client. Short bursts of twice as many are fine.")
}

func envName(flagName string) string {
	return "SKWER_" + strings.ToUpper(strings.ReplaceAll(flagName, "-", "_"))
}

func loadConfig(args []string) (Config, error) {
	var c Config
	fs := flag.NewFlagSet("skwer serve", flag.ContinueOnError)
	c.bind(fs)
	var err error
	fs.VisitAll(func(f *flag.Flag) {
		if v, ok := os.LookupEnv(envName(f.Name)); ok {
			if e := fs.Set(f.Name, v); e != nil && err == nil {
				err = fmt.Errorf("%s: %w", envName(f.Name), e)
			}
		}
	})
	if err != nil {
		return c, err
	}
	if err = fs.Parse(args); err != nil {
		return c, err
	}
	if fs.NArg() > 0 {
		return c, fmt.Errorf("unexpected argument %q", fs.Arg(0))
	}
	if c.Tick < 5*time.Millisecond || c.Save <= 0 || c.Grace < 0 ||
		c.MaxPeers < 1 || c.MaxTopics < 1 || c.MaxEntities < 1 || c.MaxValue < 2 || c.RateMsgs < 1 {
		return c, fmt.Errorf("tick must be at least 5ms, save must be positive, and all limits at least 1")
	}
	return c, nil
}

func writeConfigTable(w io.Writer) {
	var c Config
	fs := flag.NewFlagSet("", flag.ContinueOnError)
	c.bind(fs)
	fmt.Fprintln(w, "| Flag | Environment | Default | Meaning |\n|---|---|---|---|")
	fs.VisitAll(func(f *flag.Flag) {
		d := f.DefValue
		if d == "" {
			d = `""`
		}
		fmt.Fprintf(w, "| `--%s` | `%s` | `%s` | %s |\n", f.Name, envName(f.Name), d, f.Usage)
	})
}
