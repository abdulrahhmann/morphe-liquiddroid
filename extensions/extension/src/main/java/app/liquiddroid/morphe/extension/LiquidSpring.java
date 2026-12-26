package app.liquiddroid.morphe.extension;

/**
 * Analytical time-based spring integrator ported directly from LiquidDroid's dynamics.rs.
 * Supports underdamped (damping = 0.8) and critically damped (damping = 1.0) solutions
 * with zero allocations per step.
 *
 * Used for LiquidDroid's contact lighting:
 * - 10 Hz critically damped rise on press (response = 0.1s)
 * - 2 Hz critically damped expansion and dissipation on release (response = 0.5s)
 */
final class LiquidSpring {

    private static final double TAU = Math.PI * 2.0;

    private double x;
    private double velocity;
    private double target;

    LiquidSpring(float initial) {
        double v = Float.isFinite(initial) ? initial : 0.0;
        this.x = v;
        this.target = v;
        this.velocity = 0.0;
    }

    void retarget(float nextTarget) {
        if (Float.isFinite(nextTarget)) {
            this.target = nextTarget;
        }
    }

    void snap(float value) {
        double v = Float.isFinite(value) ? value : 0.0;
        this.x = v;
        this.target = v;
        this.velocity = 0.0;
    }

    float position() {
        return (float) x;
    }

    boolean isActive() {
        return x != target || velocity != 0.0;
    }

    void finish() {
        x = target;
        velocity = 0.0;
    }

    /**
     * Exact critically damped solution (damping = 1.0), used by LiquidDroid's contact light.
     */
    void stepCriticallyDamped(double seconds, double frequencyHz) {
        double response = frequencyHz > 0.0 ? (1.0 / frequencyHz) : 0.1;
        integrate(seconds, response, 1.0, 0.0005);
    }

    /**
     * Exact underdamped solution (damping = 0.8), matching dynamics.rs Spring::step.
     */
    void step(double seconds, double response) {
        integrate(seconds, response, 0.8, 0.0001);
    }

    private void integrate(double seconds, double response, double damping, double tolerance) {
        if (!isActive() || !(seconds > 0.0 && Double.isFinite(seconds))) {
            return;
        }
        if (!Double.isFinite(response) || response <= 0.0 || seconds > 2.0) {
            finish();
            return;
        }
        double clampedResponse = Math.max(0.04, Math.min(2.0, response));
        double omega = TAU / clampedResponse;
        double decay = damping * omega;
        double disc = Math.max(0.0, 1.0 - damping * damping);
        double frequency = Math.sqrt(disc) * omega;

        double scaled;
        double cos;
        if (frequency == 0.0) {
            // lim sin(wt)/w = t at critical damping.
            scaled = seconds;
            cos = 1.0;
        } else {
            double angle = frequency * seconds;
            scaled = Math.sin(angle) / frequency;
            cos = Math.cos(angle);
        }

        double envelope = Math.exp(-decay * seconds);
        double delta = x - target;
        x = target + envelope * (delta * cos + (velocity + decay * delta) * scaled);
        velocity = envelope * (velocity * cos - (decay * velocity + omega * omega * delta) * scaled);

        if (Math.abs(x - target) < tolerance && Math.abs(velocity) < 10.0 * tolerance) {
            finish();
        }
    }
}
