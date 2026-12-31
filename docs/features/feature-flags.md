# Feature Flags

Excalibase GraphQL supports feature flags for flexible configuration and deployment strategies.

## Available Feature Flags

### NATS CDC Subscription

**Property:** `app.nats.enabled`
**Type:** `boolean`
**Default:** `false`

Controls whether excalibase-graphql connects to NATS JetStream to receive CDC events from [excalibase-watcher](https://github.com/excalibase/excalibase-watcher). When enabled, real-time GraphQL subscriptions are powered by watcher events. When disabled, a subscription is refused with `realtime_unavailable: realtime needs NATS`: the engine never accepts a subscription it cannot deliver. The resolvers still exist in the schema.

```yaml
app:
  nats:
    enabled: true                    # Enable NATS CDC subscription
    url: nats://localhost:4222       # NATS server URL
    stream-name: CDC                 # JetStream stream name
    subject-prefix: cdc              # Subject prefix
```

**See:** [Real-Time Subscriptions Documentation](./subscriptions.md)

## Configuration Patterns

### Environment Variables

```yaml
app:
  nats:
    enabled: ${APP_NATS_ENABLED:false}
```

```bash
export APP_NATS_ENABLED=true   # Enable
export APP_NATS_ENABLED=false  # Disable
```

### Environment-Specific Configuration

The engine runs on Micronaut, so a file named for an environment is read when that environment is active
(`MICRONAUT_ENVIRONMENTS=prod`):

```yaml
# application-dev.yml
app:
  nats:
    enabled: false  # No watcher in local development

# application-prod.yml
app:
  nats:
    enabled: true   # Subscriptions fed by excalibase-watcher
```

### Runtime Toggle (Future)

Feature flags may support runtime toggling in future versions through:
- Admin REST endpoints
- JMX beans
- Configuration refresh events

## Best Practices

1. **Use Environment Variables:** Allow runtime configuration without code changes
2. **Document Changes:** Always document feature flag changes in deployment notes
3. **Test Both States:** Ensure functionality works with flags both enabled and disabled
4. **Monitor Impact:** Watch performance and security metrics when toggling flags
5. **Plan Rollback:** Always have a rollback strategy for feature flag changes

## Adding New Feature Flags

When adding new feature flags:

1. **Add the property** to `modules/excalibase-graphql-api/src/main/resources/application.yml` with a safe default, and
   an environment variable if it should be set at deploy time (`${APP_NEW_FEATURE:false}`).
2. **Read it** where it is used, with `@Value("${app.new-feature:false}")`.
3. **Document** the flag and its default.
4. **Test** both the enabled and the disabled state.

## Current Limitations

- Feature flags currently require application restart to take effect
- No runtime monitoring dashboard (planned for future releases)
- Limited to boolean flags (no A/B testing percentages yet)

## Future Enhancements

- **Runtime Toggle:** Change flags without restart
- **Percentage Rollouts:** Gradual rollouts to percentage of users  
- **Monitoring Dashboard:** Real-time feature flag status and metrics
- **Conditional Logic:** Complex conditions based on user attributes
- **Audit Trail:** Track all feature flag changes with timestamps and users
- Or integrate with third-party feature flag providers (e.g., LaunchDarkly, Unleash, ConfigCat) for advanced flag management and dynamic toggling