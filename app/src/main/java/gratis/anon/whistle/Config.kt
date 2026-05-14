package gratis.anon.whistle

/** Compile-time configuration. Centralised here so a change to the tip-portal
 *  onion only needs to touch one file (and a release rebuild). */
object Config {
    /**
     * GlobaLeaks tip portal onion address.
     *
     * This is the anonymous.gratis whistleblower deployment. Submissions land
     * in the GlobaLeaks admin console accessible at the operator's onion.
     */
    const val TIP_ONION = "ieyezgeojxw73hv4szrkbreea3rd6ri7xfbevngi63uabothn226euyd.onion"
}
