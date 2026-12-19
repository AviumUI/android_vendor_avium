package generator

import (
	"fmt"
	"strings"

	"android/soong/android"
)

func lineageExpandVariables(ctx android.ModuleContext, in string) string {
	lineageVars := ctx.Config().VendorConfig("lineageVarsPlugin")

	out, err := android.Expand(in, func(name string) (string, error) {
		if lineageVars.IsSet(name) {
			return lineageVars.String(name), nil
		}
		if name == "location" || strings.HasPrefix(name, "location ") || name == "genDir" {
			// Preserve generator built-in variables for the second expansion pass.
			return fmt.Sprintf("$(%s)", name), nil
		}
		return "", nil
	})

	if err != nil {
		ctx.PropertyErrorf("%s: %s", in, err.Error())
		return ""
	}

	return out
}
